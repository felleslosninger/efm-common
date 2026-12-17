# Changelog

## Neste versjon

### Feilrettingar
- MOVE-5647: `CreateCMSEncryptedAsice` (`dokumentpakking`) let ikkje lenger tråden som lagar ASiC-en, bli ståande og
  vente når krypteringa feilar før ho les ASiC-en, t.d. på eit sertifikat som ikkje kan kodast, eller når tråden som
  krypterer, ikkje kan startast. Før vart ASiC-pipa berre lukka når oppsettet av krypteringa hadde lukkast, så
  skrivaren hang for alltid når ASiC-en var større enn pipa (32 KiB). Det kosta éin tråd per forsøk. Feilen fanst òg
  før 5.4.0.
  - Krypteringa er no eit steg i ASiC-pipa (`andThen` med `Reject`, `andFinally` med `WritableResource`), så `Pipe`
    lukkar ASiC-pipa når krypteringa er ferdig, feilar eller ikkje kan startast. Reglane frå MOVE-5641 og MOVE-5642
    gjeld då: den første feilen går til `reject` først, og feilen lukkinga gir hos ASiC-skrivaren, blir ikkje sendt.
    Kan ikkje tråden som krypterer, startast, går feilen no til `reject` før han blir kasta. Feilar krypteringa medan
    ho les ASiC-en, t.d. når utdata feilar, blir «Pipe closed» frå ASiC-skrivaren ikkje lenger sendt til `reject`. Før
    kunne han kome før krypteringsfeilen og skjule han.
  - `CreateAsice.createAsicePipe` gir pipa ASiC-en blir skriven til, for den som vil lese ho som eit steg.
  - Den som les ressursen `createCmsEncryptedAsice(Input, Reject)` gir, er framleis ikkje eit steg, og må lese til
    slutten eller lukke han. Det same gjeld andre som sender ein `PipeResource` til `CreateCMSDocument.encrypt`.
- MOVE-5642: To svakheiter i `Pipe` og `ResourceUtils.createPipedResource` (`io`) som vart funne under MOVE-5641.
  - Eit steg i `andThen` som returnerer utan å lese inndata til slutten, let ikkje lenger skrivaren før seg bli
    ståande og vente. Inndata blir no alltid lukka når steget er ferdig, og skrivaren før feilar då når han skriv meir
    enn pipa held. Før vart dei berre lukka når steget feila, og skrivaren kunne hengje for alltid, sidan tråden som
    las sist, er ein trådpool-tråd som lever vidare. `andFinally` lukka allereie inndata når han var ferdig.
  - Å stoppe tidleg utan feil er eit gyldig val for steg i både `andThen` og `andFinally`, ikkje ein feil, sidan t.d.
    `ZipInputStream` ikkje les sentralkatalogen. Den feilen lukkinga gir hos skrivaren før, blir difor ikkje sendt til
    `reject`, slik at `PromiseMaker` ikkje rullar tilbake. Det gjeld òg når steget lukkar inndata sjølv, men berre
    feilen som kjem av at skrivaren skreiv etter lukkinga, kjent att på at skrivefeilen er blant årsakene (ikkje når
    skrivaren vart avbroten medan han venta på plass). Andre feil
    hos han blir framleis sende til `reject`, òg når dei kjem etterpå, så om ein seinare feil der blir sendt, kan avhenge
    av om han kjem før neste skriving. Eit steg som må vite at det las alt, må lese til slutten.
  - Når eit steg feilar eller ikkje kan startast, går feilen hans til `reject` som i MOVE-5641 (og blir kasta for
    `andFinally` og når steget ikkje kan startast). Feilen lukkinga fører til hos skrivaren før, blir no ikkje sendt til
    `reject` i det heile, i staden for berre å kome etter.
  - Ein lesar av `outlet()` direkte, t.d. gjennom `PipeResource`, er ikkje eit steg. Lukkar han før slutten, blir
    feilen det gir hos skrivaren, framleis sendt til `reject`. Kjeder som les `outlet()` i skrivaren til neste pipe i
    staden for å bruke `andThen`, får difor ikkje det nye, òg når lesaren er ein `ZipInputStream`.
    (`createPipedResource` har sin eigen regel frå MOVE-5641: at lesaren lukkar, er ikkje ein feil.)
  - `createPipedResource` skriv no i pipa sin eigen tråd, ikkje i trådane fluxen sender i. Lesaren fekk før
    «Write end dead» om tråden som sende ein bit, var borte før neste bit kom, sjølv om nedlastinga var heil. Det kan
    skje med schedulerar som lagar ein ny tråd per oppgåve eller lèt trådar døy mellom bitar, ikkje med Netty sine
    event-loopar. Ei full pipe blokkerer heller ikkje lenger tråden fluxen sender i. Bitar som ikkje vart skrivne, blir
    frigjorde når fluxen blir kansellert. Ein bit blir bedd om om gongen, etter at den før er skriven, som før. Ein
    synkron flux, som sender i skrivetråden medan han blir abonnert på eller bedd om meir, får det han sender skrive
    med ein gong, så han kan vente på lesaren. Når lesaren lukkar, blir fluxen kansellert med ein gong, òg om han
    ventar i skrivetråden.
  - Ein feil frå fluxen går no til lesaren og `reject` som han er, òg når han er sjekka (t.d. `PrematureCloseException`),
    ikkje pakka inn i `ReactiveException`.
- MOVE-5641: Ein `Pipe` (`io`) der skrivetråden feilar, ser ikkje lenger ut som ein vanleg slutt på straumen for lesaren.
  Før vart innløpet lukka som om skrivaren var ferdig, og feilen gjekk berre til `reject`. Lesaren kunne difor lagre
  avkorta data, t.d. ein ASiC utan vedlegg ved broten nedlasting, og transaksjonen vart committa.
  - Lesaren får no ein `IOException` med feilen som årsak der slutten ville ha vore. Det som vart skrive før feilen,
    kan framleis lesast. Det er aldri ein `EOFException`, sidan t.d. `ZipInputStream` tek det for slutten.
  - Feilen går til `reject` før lesaren kan sjå han. I ei `andThen`-kjede er det difor den første feilen som går til
    `reject` først, ikkje feilen han fører til lenger ned i kjeda.
  - Når skrivaren sjølv lukkar innløpet, blir det berre flusha. Pipa lukkar det når skrivaren har returnert eller
    feila, så lesaren ser ikkje slutten før då. Ein skrivar som lukkar innløpet og så ventar på lesaren, vil difor
    hengje. Ingen av skrivarane i efm-common gjer det.
  - Når skrivaren i ein `andThen` feilar eller ikkje kan startast, blir utløpet han les frå, lukka, så skrivaren
    før han ikkje ventar på ein lesar for alltid. `andFinally` lukkar utløpet òg når lesaren feilar. Feilen som
    gjorde at utløpet vart lukka (frå lesaren, eller at skrivaren ikkje kunne startast), går til `reject` før
    utløpet blir lukka, og blir så kasta. Feilen lukkinga fører til hos skrivaren før, kjem difor ikkje først.
  - `ResourceUtils.createPipedResource` ventar no på fluxen og sender feilen hans vidare til lesaren og til `reject`.
    Før vart ein feil i fluxen berre logga av Reactor, og lesaren fekk ein vanleg slutt. Ein flux som sender i andre
    trådar (t.d. frå `WebClient`), gav før ein tom eller avkorta straum, sidan pipa vart lukka med ein gong.
    Når lesaren lukkar straumen, blir fluxen avbroten, òg når han ikkje sender meir, så skrivetråden ikkje ventar
    på han for alltid. At lesaren lukkar, er ikkje ein feil og går ikkje til `reject`, heller ikkje når skrivinga
    eller fluxen feilar av di lesaren har lukka (t.d. fordi avbrytinga avbryt tråden fluxen sender i).
  - `PromiseMaker` rullar no tilbake transaksjonen når noko er sendt til `reject` før handlinga returnerer, òg når
    handlinga ikkje kastar. `await()` kastar i det tilfellet, så det som vart lagra, skal ikkje committast. API-et er
    uendra. Ein feil som kjem til `reject` etter at handlinga har returnert, kan ikkje rulle henne tilbake, så ei
    handling som lagrar det ho les frå ei pipe, bør lese til slutten først.
- MOVE-5590: SBDH-modellen (`domain`) har no `@Valid` berre på typeargumentet (t.d. `Set<@Valid Partner>`), ikkje på
  sjølve `Set`-en. Hibernate Validator loggar difor ikkje lenger åtvaringa HV000271 for `sender`, `receiver`,
  `scope`, `scopeInformation`, `manifestItem` og `contactInformation`. `@ConvertGroup` for `sender` og `receiver` er
  flytta same stad, så valideringa er uendra.
- MOVE-5323: `JwtTokenClient.fetchToken()` har no tidsavbrot mot token-endepunktet, slik at eit endepunkt som heng
  ikkje held tråden til kallaren utan grense. Standard er 5 s for tilkopling og 10 s for heile kallet.
  - Kan setjast med `connectTimeout` og `readTimeout` (`Duration`) i `JwtTokenConfig`. `null` gir standardverdiane.
    `readTimeout` er samla tid frå førespurnaden blir send til heile svaret er lese, tilkopling medrekna.
  - Verdiar under 1 ms (òg `0`) blir avviste med `IllegalArgumentException` når klienten blir laga, sidan 0 elles hadde vore «ingen grense».
    Skriv eining i properties (t.d. `5s`); eit tal utan eining blir tolka som millisekund.
  - Ved tidsavbrot og andre I/O-feil kastar `fetchToken()` `ResourceAccessException`, òg når feilen skjer midt i body.
    Han blir ikkje prøvd på nytt av `@Retryable`, som berre gjeld `HttpClientErrorException`.
  - `fetchToken()` brukar no alltid JDK sin `HttpClient` (HTTP/1.1) i staden for den HTTP-klienten `RestClient` fann på classpath
    (Apache HttpClient, Jetty eller Reactor Netty). JDK-klienten følgjer JVM-ens standard proxy- og TLS-oppsett
    (`https.proxyHost`, `http.nonProxyHosts`, `javax.net.ssl.trustStore`), så appar som set desse kan få token-kallet gjennom ein proxy dei ikkje gjekk gjennom før.
  - Kvar `JwtTokenClient` har sin eigen `HttpClient` med eigne trådar, så lag klienten éin gong og gjenbruk han.
- MOVE-5499: `JwtTokenClient.fetchTokenMono()` har no dei same tidsavbrota som `fetchToken()` (`connectTimeout` og `readTimeout`
  i `JwtTokenConfig`, med same standardverdiar og validering). Før kunne eit token-endepunkt som tok imot tilkoplinga men aldri svara,
  gjere at første forsøket aldri fullførte, så retry aldri slo inn.
  - `readTimeout` gjeld kvart forsøk, frå forsøket startar (signering, DNS og tilkopling medrekna) til heile svaret er lese.
    Eit forsøk som går ut på tid, feilar med `TimeoutException` og blir prøvd på nytt som ved andre feil.
  - Retry er elles uendra (uendeleg mange forsøk, òg ved 4xx). `block()` utan grense mot eit endepunkt som aldri svarar,
    returnerer difor framleis ikkje, men kallet prøver no på nytt i staden for å hengje på første forsøket.
  - Med Reactor Netty på classpath (standard med `spring-boot-starter-webflux`) blir Reactor Netty framleis brukt med same oppsett
    som før (gzip og proxy frå system properties), no med `connectTimeout` i staden for Netty sin standard på 30 s.
    Utan Reactor Netty brukar `fetchTokenMono()` JDK sin `HttpClient` (HTTP/1.1) som `fetchToken()`,
    i staden for den HTTP-klienten `WebClient` fann (t.d. Jetty). Då loggar Reactor ein ERROR «Operator called default onErrorDropped»
    når eit forsøk går ut på tid; den kan ignorerast.
- MOVE-5430: `MarkerFactory.senderMarker` hashar no fødselsnummer (SHA-256) slik `receiverMarker` alt gjorde.
  Loggfeltet `sender_org_number` inneheld difor ein hash, ikkje fødselsnummeret, når avsendar er ein person.
  Søk i sentral logg på avsendar som er person må gjerast på hashen. Orgnummer står framleis i klårtekst.
  - `IdentifierHasher.hashIfPersonnr` tek no imot `null` og returnerer `null`, så markørane krasjar ikkje når avsendar eller mottakar manglar.

## 5.0.0

### Breaking Changes
- MOVE-5436: `security` dreg ikkje lenger inn `spring-boot-starter-webflux` (avhengigheita er no `optional`).
  - `JwtTokenClient.fetchToken()` og `generateJWT()` fungerer utan webflux. `fetchToken()` brukar no `RestClient` i staden for `RestTemplate`.
  - Appar som brukar `JwtTokenClient.fetchTokenMono()` eller `JwtWebClient` må sjølve leggje til `spring-boot-starter-webflux`
    (t.d. efm-dpv-proxy, efm-move-admin, efm-sr-proxy, og efm-integrasjonspunkt viss det ikkje alt har webflux direkte).
  - `JwtTokenClient` deklarerer framleis metodar som returnerer `Mono`. Utan reactor på classpath kan han difor ikkje
    inspiserast med refleksjon (t.d. registrerast som Spring-`@Bean` eller mockast). Lag han med `new JwtTokenClient(...)` slik ks-fiks gjer.
  - `dokumentpakking` har no `spring-boot-starter-webflux` som eigen avhengigheit, så brukarane der merkar inga endring.

## 4.0.0

### Breaking Changes
- MOVE-5376: `Iso6523` validerer strengare. Valideringa skjer no i konstruktøren og gjeld difor `parse`, `of` og alle `with`-metodane:
  - Organisasjonsidentifikatoren kan berre innehalde `A-Z`, `a-z`, `0-9`, `.`, `_` og `-` (maks 35 teikn).
    Mellomrom, kontrollteikn, `<`, `>`, `"`, `;`, `/` og andre teikn blir avviste for alle ICD-ar.
  - For ICD `0192` må organisasjonsidentifikatoren vere nøyaktig 9 siffer. `0192:fiken` og liknande blir avvist.
  - Organisasjonsdel-identifikatoren (t.d. `MP//Vergemålsetaten`) kan framleis innehalde `/` og Unicode-bokstavar,
    men ikkje mellomrom, kontroll- og formatteikn, `:`, `<`, `>`, `"`, `'`, `` ` ``, `;`, `&` eller `\`.
  - Ugyldige verdiar som alt ligg i databasar vil gi `IllegalArgumentException` når dei blir lesne via `Iso6523Converter`/`Iso6523TypeDescriptor`.
- Kontrollsifferet (modulus 11) for ICD `0192` blir **ikkje** sjekka i `parse`, slik at eksisterande data og testdata som `987654321` framleis kan lesast.
  Bruk nye `Iso6523.parseStrict` / `Iso6523.isValidStrict` når ny input skal validerast, t.d. i `@Iso6523`-validatoren.
- Feilmeldingar frå `Iso6523` og `PartnerIdentifier.parse` erstattar kontroll- og formatteikn (t.d. CR/LF) med `?`.

## 2.x.y

### Breaking Changes i v 2.x.y
- Modulen `security` har ikke lenger støtte for den eldre (og deprecated) Spring Security 2.5.x.
  Det betyr i praksis at `Oauth2JwtAccessTokenProvider` er fjernet fra modulen og klienter som baserte seg på denne  
  må skrive om til nyere Spring Security og f.eks. benytte [JwtTokenClient.java](security/src/main/java/no/difi/move/common/oauth/JwtTokenClient.java)
  direkte selv.

- Modulen `ad` har blitt fjernet, den har berre vore i bruk i Organization-registry og move-admin,
  men er blitt ertsatta av  midlertidig hardkoda innloggingsfunksjonalitet.
  Finst ein oppgåve på å erstatte pålogging med Entra ID : https://digdir.atlassian.net/browse/MOVE-2184

- Modulen `spring-converter` ble besluttet fjernet, den har ikke blitt tatt i bruk og det er andre varianter lokalt i applikasjonene.
  Søk etter `Iso6523Converter` på github ga heller ingen indikjasjon på at den var i bruk.

- Modulen `cloud` ble besluttet fjernet, Spring Cloud Config står på lista over "teknologi" vi migrere vekk fra.

### Andre endringer i v2.x.y
- ✅ Generell oppgradering av alle avhengigheter og plugins
- ✅ Byttet fra `org.codehaus.mojo:jaxb2-maven-plugin` til `org.jvnet.jaxb:jaxb-maven-plugin` for XML Schema kodegenerering
- ✅ Endret fra tomakehurst-jre8 wiremock til nyeste offisielle fra org.wiremock
