package no.difi.move.common.oauth;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.resilience.annotation.Retryable;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.*;

/**
 * Hentar token frå token-endepunktet med JWT bearer grant.
 * <p>
 * {@link #fetchToken()} og {@link #generateJWT()} krev ikkje webflux på classpath.
 * {@link #fetchTokenMono()} krev at appen sjølv har {@code spring-boot-starter-webflux} som avhengigheit.
 * <p>
 * {@link #fetchToken()} og {@link #fetchTokenMono()} har tidsavbrot for tilkopling og svar
 * ({@link JwtTokenConfig#getConnectTimeout()} og {@link JwtTokenConfig#getReadTimeout()}), slik at eit token-endepunkt
 * som heng ikkje held kallaren utan grense. Ved tidsavbrot og andre I/O-feil kastar {@link #fetchToken()}
 * {@link ResourceAccessException}. I {@link #fetchTokenMono()} feilar forsøket, og det blir prøvd på nytt som ved
 * andre feil. Tidsavbrota blir lesne frå konfigurasjonen når klienten blir laga; seinare endringar i
 * {@link JwtTokenConfig} har ingen verknad.
 * <p>
 * Kvar klient har sin eigen {@link HttpClient} med eigne trådar (og ein til når {@link #fetchTokenMono()} blir
 * brukt utan Reactor Netty på classpath; med Reactor Netty blir dei delte Reactor Netty-ressursane brukte), så klienten
 * er meint å leve lenge (t.d. éin per token-endepunkt), ikkje lagast per kall.
 */
@Slf4j
@SuppressWarnings("unused")
public class JwtTokenClient {

    public static final TimeZone DEFAULT_TIME_ZONE = TimeZone.getTimeZone("Europe/Oslo");
    public static final ZoneId DEFAULT_ZONE_ID = DEFAULT_TIME_ZONE.toZoneId();

    private final JwtTokenConfig config;
    private final Duration connectTimeout;
    private final Duration readTimeout;
    private final RestClient restClient;
    private final JWSHeader jwsHeader;
    private final RSASSASigner signer;

    // Blir laga først når fetchTokenMono() blir kalla, slik at webflux ikkje trengst for det synkrone API-et.
    private volatile ReactiveJwtTokenFetcher reactiveFetcher;

    public JwtTokenClient(JwtTokenConfig config) {
        this.config = config;
        this.connectTimeout = connectTimeout(config);
        this.readTimeout = readTimeout(config);
        this.restClient = RestClient.builder()
            .requestFactory(createRequestFactory(connectTimeout, readTimeout))
            .defaultStatusHandler(new OidcErrorHandler())
            .build();

        this.jwsHeader = JwtHeaderAndSignerFactory.getJwsHeader(config);
        this.signer = JwtHeaderAndSignerFactory.getSigner(config);
    }

    /**
     * Vel request factory sjølv i staden for den RestClient finn på classpath (t.d. Reactor Netty, som ikkje har
     * svartidsavbrot som standard). JDK-klienten treng inga ekstra avhengigheit, prøver ikkje POST på nytt av seg
     * sjølv, og er låst til HTTP/1.1 så han ikkje prøver h2c-oppgradering over http.
     */
    private static JdkClientHttpRequestFactory createRequestFactory(Duration connectTimeout, Duration readTimeout) {
        HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(connectTimeout)
            .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(readTimeout);
        return requestFactory;
    }

    static Duration connectTimeout(JwtTokenConfig config) {
        return validTimeout("connectTimeout", config.getConnectTimeout(), JwtTokenConfig.DEFAULT_CONNECT_TIMEOUT);
    }

    static Duration readTimeout(JwtTokenConfig config) {
        return validTimeout("readTimeout", config.getReadTimeout(), JwtTokenConfig.DEFAULT_READ_TIMEOUT);
    }

    /**
     * {@code null} gir standardverdien. 0 og negative verdiar blir avviste: JdkClientHttpRequestFactory tolkar
     * 0 som «ingen grense», og det er nettopp det tidsavbrota skal hindre.
     */
    private static Duration validTimeout(String name, Duration value, Duration defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value.toMillis() < 1) {
            throw new IllegalArgumentException("JwtTokenConfig." + name + " må vere minst 1 ms, men var " + value
                + ". Utelat verdien for å bruke standard (" + defaultValue + ").");
        }
        return value;
    }

    public Mono<JwtTokenResponse> fetchTokenMono() {
        return fetchTokenMono(new JwtTokenInput(), null);
    }

    public Mono<JwtTokenResponse> fetchTokenMono(JwtTokenInput input) {
        return fetchTokenMonoInternal(input, null);
    }

    public Mono<JwtTokenResponse> fetchTokenMono(JwtTokenInput input, JwtTokenAdditionalClaims additionalClaims) {
        return fetchTokenMonoInternal(input, additionalClaims);
    }

    private Mono<JwtTokenResponse> fetchTokenMonoInternal(JwtTokenInput input, JwtTokenAdditionalClaims additionalClaims) {
        return getReactiveFetcher().fetchTokenMono(() -> createTokenRequestForm(input, additionalClaims));
    }

    private ReactiveJwtTokenFetcher getReactiveFetcher() {
        ReactiveJwtTokenFetcher fetcher = reactiveFetcher;
        if (fetcher == null) {
            synchronized (this) {
                fetcher = reactiveFetcher;
                if (fetcher == null) {
                    fetcher = new ReactiveJwtTokenFetcher(config.getTokenUri(), connectTimeout, readTimeout);
                    reactiveFetcher = fetcher;
                }
            }
        }
        return fetcher;
    }

    @Retryable(value = HttpClientErrorException.class, maxRetries = Integer.MAX_VALUE, delay = 5000, maxDelay = 1000 * 60 * 60, multiplier = 3)
    public JwtTokenResponse fetchToken() {
        return fetchToken(new JwtTokenInput(), null);
    }

    @Retryable(value = HttpClientErrorException.class, maxRetries = Integer.MAX_VALUE, delay = 5000, maxDelay = 1000 * 60 * 60, multiplier = 3)
    public JwtTokenResponse fetchToken(JwtTokenInput input) {
        return fetchTokenInternal(input, null);
    }

    @Retryable(value = HttpClientErrorException.class, maxRetries = Integer.MAX_VALUE, delay = 5000, maxDelay = 1000 * 60 * 60, multiplier = 3)
    public JwtTokenResponse fetchToken(JwtTokenInput input, JwtTokenAdditionalClaims additionalClaims) {
        return fetchTokenInternal(input, additionalClaims);
    }

    private JwtTokenResponse fetchTokenInternal(JwtTokenInput input, JwtTokenAdditionalClaims additionalClaims) {
        try {
            return restClient.post()
                .uri(config.getTokenUri())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .accept(MediaType.APPLICATION_JSON)
                .body(createTokenRequestForm(input, additionalClaims))
                .retrieve()
                .body(JwtTokenResponse.class);
        } catch (ResourceAccessException | RestClientResponseException e) {
            throw e;
        } catch (RestClientException e) {
            // Når tidsavbrotet slår til etter at headerane er komne, stengjer Spring body-straumen, og RestClient
            // pakkar IOException-en inn i ein generell RestClientException. Gjer han om til ResourceAccessException,
            // slik at I/O-feil og tidsavbrot alltid gir same unntak uansett når dei skjer.
            IOException ioException = findIOException(e);
            if (ioException == null) {
                throw e;
            }
            throw new ResourceAccessException("I/O error reading response from token endpoint "
                + config.getTokenUri() + ": " + ioException.getMessage(), ioException);
        }
    }

    private static IOException findIOException(Throwable throwable) {
        for (Throwable t = throwable; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof IOException ioException) {
                return ioException;
            }
        }
        return null;
    }

    private LinkedMultiValueMap<String, String> createTokenRequestForm(JwtTokenInput input, JwtTokenAdditionalClaims additionalClaims) {
        LinkedMultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer");
        form.add("assertion", generateJWT(input, additionalClaims));
        return form;
    }

    public String generateJWT() {
        return generateJWT(new JwtTokenInput());
    }

    public String generateJWT(JwtTokenInput input) {
        return generateJWTInternal(input, null);
    }

    public String generateJWT(JwtTokenInput input, JwtTokenAdditionalClaims additionalClaims) {
        return generateJWTInternal(input, additionalClaims);
    }

    private String generateJWTInternal(JwtTokenInput input, JwtTokenAdditionalClaims additionalClaims) {
        JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder()
            .audience(Optional.ofNullable(input.getAudience()).orElse(config.getAudience()))
            .issuer(Optional.ofNullable(input.getClientId()).orElse(config.getClientId()))
            .claim("scope", getScopeString(input))
            .jwtID(UUID.randomUUID().toString())
            .issueTime(Date.from(OffsetDateTime.now(DEFAULT_ZONE_ID).toInstant()))
            .expirationTime(Date.from(OffsetDateTime.now(DEFAULT_ZONE_ID).toInstant().plusSeconds(120)));

        Optional.ofNullable(input.getConsumerOrg())
            .ifPresent(consumerOrg -> builder.claim("consumer_org", consumerOrg));

        Optional.ofNullable(input.getOnBehalfOf())
            .ifPresent(onBehalfOf -> builder.claim("iss_onbehalfof", onBehalfOf));

        if (additionalClaims != null) {
            additionalClaims.getClaims().forEach(builder::claim);
        }

        JWTClaimsSet claims = builder
            .build();

        SignedJWT signedJWT = new SignedJWT(jwsHeader, claims);
        try {
            signedJWT.sign(signer);
        } catch (JOSEException e) {
            log.error("Error occured during signing of JWT", e);
        }

        String serializedJwt = signedJWT.serialize();

        String[] chunks = serializedJwt.split("\\.");

        java.util.Base64.Decoder decoder = java.util.Base64.getUrlDecoder();

        String payload = new String(decoder.decode(chunks[1]));

        log.info("Payload: {}", payload);
        log.debug("SerializedJWT: {}", serializedJwt);

        return serializedJwt;
    }

    private String getScopeString(JwtTokenInput input) {
        List<String> scopes = Optional.ofNullable(input.getScopes()).orElse(config.getScopes());
        return scopes.stream().reduce((a, b) -> a + " " + b).orElse("");
    }
}
