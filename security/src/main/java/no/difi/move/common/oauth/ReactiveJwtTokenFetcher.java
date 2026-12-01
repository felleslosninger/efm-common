package no.difi.move.common.oauth;

import io.netty.channel.ChannelOption;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ClientHttpConnector;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.util.ClassUtils;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.function.Supplier;

/**
 * Den reaktive delen av {@link JwtTokenClient}. Ligg i eigen klasse slik at {@link JwtTokenClient}
 * kan lastast og brukast utan webflux på classpath. Klassen blir først lasta når
 * {@link JwtTokenClient#fetchTokenMono()} blir kalla.
 * <p>
 * Kvart forsøk har same tidsavbrot som {@link JwtTokenClient#fetchToken()}: {@code connectTimeout} for å opne
 * tilkoplinga og {@code readTimeout} for heile forsøket, frå forsøket startar (signering av JWT, DNS og tilkopling
 * medrekna) til heile svaret er lese. Når eit forsøk går ut på tid, blir det prøvd på nytt som ved andre feil.
 */
@Slf4j
class ReactiveJwtTokenFetcher {

    private static final boolean REACTOR_NETTY_PRESENT =
        ClassUtils.isPresent("reactor.netty.http.client.HttpClient", ReactiveJwtTokenFetcher.class.getClassLoader());

    private final WebClient wc;
    private final Duration readTimeout;

    ReactiveJwtTokenFetcher(String tokenUri, Duration connectTimeout, Duration readTimeout) {
        this(tokenUri, createConnector(connectTimeout, REACTOR_NETTY_PRESENT), readTimeout);
    }

    ReactiveJwtTokenFetcher(String tokenUri, ClientHttpConnector connector, Duration readTimeout) {
        this.wc = WebClient.builder()
            .baseUrl(tokenUri)
            .clientConnector(connector)
            .build();
        this.readTimeout = readTimeout;
    }

    /**
     * Brukar Reactor Netty når det er på classpath, med same oppsett som {@code WebClient.create()} gav før
     * (gzip og proxy frå system properties), men med {@code connectTimeout} i staden for Netty sin standard på 30 s.
     * Elles JDK sin {@link HttpClient} (HTTP/1.1), same som i {@link JwtTokenClient#fetchToken()}, så webflux med
     * t.d. Jetty som HTTP-klient framleis fungerer.
     * <p>
     * Med JDK-klienten loggar Reactor «Operator called default onErrorDropped» når {@code readTimeout} avbryt eit
     * forsøk, fordi den avbrotne førespurnaden fullfører med feil etter at Mono-en er kansellert.
     */
    static ClientHttpConnector createConnector(Duration connectTimeout, boolean useReactorNetty) {
        if (useReactorNetty) {
            return ReactorNettyConnector.create(connectTimeout);
        }
        HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(connectTimeout)
            .build();
        return new JdkClientHttpConnector(httpClient);
    }

    Mono<JwtTokenResponse> fetchTokenMono(Supplier<LinkedMultiValueMap<String, String>> formSupplier) {
        return fetchTokenOnce(formSupplier)
            .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(2L))
                .maxBackoff(Duration.ofMinutes(1L))
                .doBeforeRetry(rs -> log.warn("Error connecting to token endpoint, retrying.. {}", rs)))
            .doOnNext(res -> log.debug("Response: {}", res))
            .cache(r -> Duration.ofSeconds(r.getExpiresIn() - 10L), t -> Duration.ZERO, () -> Duration.ZERO);
    }

    /**
     * Eitt forsøk mot token-endepunktet, utan retry. Feilar med {@link java.util.concurrent.TimeoutException}
     * når forsøket tek lenger tid enn {@code readTimeout}. Tidsavbrotet ligg på Mono-en og ikkje i HTTP-klienten,
     * slik at det verkar likt for alle HTTP-klientar og òg dekkjer eit endepunkt som stoppar midt i body.
     */
    Mono<JwtTokenResponse> fetchTokenOnce(Supplier<LinkedMultiValueMap<String, String>> formSupplier) {
        return wc.post()
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .accept(MediaType.APPLICATION_JSON)
            .body(Mono.fromSupplier(formSupplier), LinkedMultiValueMap.class)
            .retrieve()
            .onStatus(HttpStatusCode::isError, e -> e.bodyToMono(String.class)
                .flatMap(s -> Mono.error(new JwtTokenException("http status: " + e.statusCode() + ", body: " + s)))
            )
            .bodyToMono(JwtTokenResponse.class)
            .timeout(readTimeout);
    }

    /**
     * Eigen klasse så Reactor Netty-klassane berre blir lasta når Reactor Netty er på classpath.
     */
    static final class ReactorNettyConnector {

        private ReactorNettyConnector() {
        }

        static ClientHttpConnector create(Duration connectTimeout) {
            return new ReactorClientHttpConnector(createHttpClient(connectTimeout));
        }

        /**
         * Same oppsett som {@code new ReactorClientHttpConnector()} (som {@code WebClient.create()} brukar), altså
         * gzip og proxy frå JVM-ens system properties ({@code https.proxyHost} o.l.), men med {@code connectTimeout}.
         */
        static reactor.netty.http.client.HttpClient createHttpClient(Duration connectTimeout) {
            int connectTimeoutMillis = (int) Math.min(connectTimeout.toMillis(), Integer.MAX_VALUE);
            return reactor.netty.http.client.HttpClient.create()
                .compress(true)
                .proxyWithSystemProperties()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMillis);
        }
    }
}
