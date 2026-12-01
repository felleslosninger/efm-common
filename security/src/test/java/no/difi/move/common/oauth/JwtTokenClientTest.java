package no.difi.move.common.oauth;

import io.netty.channel.ChannelOption;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.ResourceAccessException;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Testar JwtTokenClient med webflux på classpath, slik appar som brukar fetchTokenMono() ser han.
 */
class JwtTokenClientTest {

    private TokenEndpointStub tokenEndpoint;

    @BeforeEach
    void setUp() throws Exception {
        tokenEndpoint = new TokenEndpointStub();
    }

    @AfterEach
    void tearDown() {
        tokenEndpoint.close();
    }

    @Test
    void fetchTokenMonoFetchesToken() {
        var client = new JwtTokenClient(tokenEndpoint.config());

        JwtTokenResponse response = client.fetchTokenMono().block(Duration.ofSeconds(10));

        assertThat(response).isNotNull();
        assertThat(response.getAccessToken()).isEqualTo("test-access-token");
        assertThat(response.getExpiresIn()).isEqualTo(120);
        assertThat(tokenEndpoint.requests()).singleElement().satisfies(request -> {
            assertThat(request.contentType()).startsWith("application/x-www-form-urlencoded");
            assertThat(request.form())
                .containsEntry("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer")
                .containsKey("assertion");
        });
    }

    @Test
    void fetchTokenMonoCachesResponseUntilExpiry() {
        var client = new JwtTokenClient(tokenEndpoint.config());
        var mono = client.fetchTokenMono();

        mono.block(Duration.ofSeconds(10));
        mono.block(Duration.ofSeconds(10));

        assertThat(tokenEndpoint.requests()).hasSize(1);
    }

    @Test
    void fetchTokenMonoRetriesWhenTokenEndpointHangs() {
        // Første forsøket heng; utan tidsavbrot ville Mono-en aldri fullføre og retry aldri slå inn.
        tokenEndpoint.respondAfterForFirst(1, Duration.ofSeconds(60));
        var config = tokenEndpoint.config();
        config.setReadTimeout(Duration.ofMillis(500));
        var client = new JwtTokenClient(config);

        JwtTokenResponse response = client.fetchTokenMono().block(Duration.ofSeconds(15));

        assertThat(response).isNotNull();
        assertThat(response.getAccessToken()).isEqualTo("test-access-token");
        assertThat(tokenEndpoint.requests()).hasSize(2);
    }

    @ParameterizedTest(name = "reactorNetty={0}")
    @ValueSource(booleans = {true, false})
    void fetchTokenMonoAttemptTimesOutWhenEndpointDoesNotRespond(boolean reactorNetty) {
        tokenEndpoint.respondAfter(Duration.ofSeconds(60));
        var fetcher = fetcher(tokenEndpoint.tokenUri(), Duration.ofSeconds(5), Duration.ofMillis(500), reactorNetty);

        assertAttemptTimesOutAfterReadTimeout(fetcher);
    }

    @ParameterizedTest(name = "reactorNetty={0}")
    @ValueSource(booleans = {true, false})
    void fetchTokenMonoAttemptTimesOutWhenBodyStalls(boolean reactorNetty) {
        tokenEndpoint.stallBodyFor(Duration.ofSeconds(60));
        var fetcher = fetcher(tokenEndpoint.tokenUri(), Duration.ofSeconds(5), Duration.ofMillis(500), reactorNetty);

        assertAttemptTimesOutAfterReadTimeout(fetcher);
    }

    /**
     * readTimeout er 500 ms. block() sitt eige tidsavbrot (30 s) gir òg ein TimeoutException som cause, så meldinga
     * og tida skil readTimeout frå det.
     */
    private static void assertAttemptTimesOutAfterReadTimeout(ReactiveJwtTokenFetcher fetcher) {
        long start = System.nanoTime();
        assertThatThrownBy(() -> fetcher.fetchTokenOnce(LinkedMultiValueMap::new).block(Duration.ofSeconds(30)))
            .rootCause()
            .isInstanceOf(TimeoutException.class)
            .hasMessageContaining("Did not observe any item");

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(450), Duration.ofSeconds(5));
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES) // Set JVM-globale proxy-properties som andre HTTP-klientar les.
    void reactorNettyClientUsesConnectTimeoutFromConfigAndSystemProxy() {
        var config = tokenEndpoint.config();
        config.setConnectTimeout(Duration.ofMillis(1234));
        String previousHost = System.getProperty("http.proxyHost");
        String previousPort = System.getProperty("http.proxyPort");
        System.setProperty("http.proxyHost", "proxy.example");
        System.setProperty("http.proxyPort", "3128");
        try {
            var httpClient = ReactiveJwtTokenFetcher.ReactorNettyConnector.createHttpClient(JwtTokenClient.connectTimeout(config));

            assertThat(httpClient.configuration().options().get(ChannelOption.CONNECT_TIMEOUT_MILLIS)).isEqualTo(1234);
            assertThat(httpClient.configuration().hasProxy()).isTrue();
            assertThat(httpClient.configuration().isAcceptGzip()).isTrue();
        } finally {
            restoreProperty("http.proxyHost", previousHost);
            restoreProperty("http.proxyPort", previousPort);
        }
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @ParameterizedTest(name = "reactorNetty={0}")
    @ValueSource(booleans = {true, false})
    void fetchTokenMonoAttemptFailsWithinConnectTimeoutWhenEndpointIsUnreachable(boolean reactorNetty) {
        // Røyktest. Ikkje-rutbar adresse: tilkoplinga får aldri svar. readTimeout er lang, så feilen må kome frå
        // connectTimeout, eller frå at nettet avviser adressa med ein gong (då beviser testen mindre). At
        // connectTimeout faktisk blir sett for Reactor Netty, er dekt av reactorNettyClientUsesConnectTimeoutFromConfigAndSystemProxy.
        var fetcher = fetcher("http://10.255.255.1/token", Duration.ofMillis(300), Duration.ofSeconds(20), reactorNetty);

        long start = System.nanoTime();
        assertThatThrownBy(() -> fetcher.fetchTokenOnce(LinkedMultiValueMap::new).block(Duration.ofSeconds(30)))
            .hasRootCauseInstanceOf(IOException.class);

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
    }

    private static ReactiveJwtTokenFetcher fetcher(String tokenUri, Duration connectTimeout, Duration readTimeout,
                                                   boolean reactorNetty) {
        return new ReactiveJwtTokenFetcher(tokenUri,
            ReactiveJwtTokenFetcher.createConnector(connectTimeout, reactorNetty), readTimeout);
    }

    @Test
    void fetchTokenWorksWithWebfluxOnClasspath() {
        var client = new JwtTokenClient(tokenEndpoint.config());

        assertThat(client.fetchToken().getAccessToken()).isEqualTo("test-access-token");
    }

    @Test
    void fetchTokenTimesOutWithWebfluxOnClasspath() {
        // Med webflux på classpath ville RestClient elles valt Reactor Netty, som ikkje har svartidsavbrot.
        tokenEndpoint.respondAfter(Duration.ofSeconds(30));
        var config = tokenEndpoint.config();
        config.setReadTimeout(Duration.ofMillis(500));
        var client = new JwtTokenClient(config);

        long start = System.nanoTime();
        assertThatThrownBy(client::fetchToken).isInstanceOf(ResourceAccessException.class);

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    }

    @Test
    void jwtWebClientBuilderCanBeCreated() {
        var client = new JwtTokenClient(tokenEndpoint.config());

        assertThat(JwtWebClient.builder("http://localhost", "test", client).build()).isNotNull();
    }
}
