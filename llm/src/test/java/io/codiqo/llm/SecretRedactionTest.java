package io.codiqo.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class SecretRedactionTest {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String TOKEN = "ghp_0123456789abcdef";

    /** a halt sends the tail of the run's log, written before the Action redacts it */
    @Test
    void scrubsPlainText() {
        String log = "[ERROR] wagon: GET https://user:" + TOKEN + "@registry/x failed\nnext line";

        assertEquals("[ERROR] wagon: GET https://user:" + SecretRedaction.PLACEHOLDER + "@registry/x failed\nnext line",
                SecretRedaction.redactText(log, Map.of("GITHUB_TOKEN", TOKEN)));
        assertEquals(StringUtils.EMPTY, SecretRedaction.redactText(null, Map.of("GITHUB_TOKEN", TOKEN)), "a halt without a log has nothing to scrub");
    }
    @Test
    void scrubsAVariableWhoseNameSaysItIsASecretAtAnyDepth() {
        ObjectNode document = MAPPER.createObjectNode();
        document.putArray("sessions").addObject().putArray("output").add("token=" + TOKEN);

        SecretRedaction.redact(document, Map.of("GITHUB_TOKEN", TOKEN));

        assertEquals("token=" + SecretRedaction.PLACEHOLDER, document.path("sessions").get(0).path("output").get(0).stringValue());
    }
    @Test
    void scrubsTheVariablesTheActionNamesAndItsOwn() {
        ObjectNode document = MAPPER.createObjectNode().put("output", "registry-login-value and codiqo-api-key-value");
        Map<String, String> environment = Map.of(
                SecretRedaction.REDACT_NAMES_VARIABLE, "REGISTRY_LOGIN,\nOTHER",
                "REGISTRY_LOGIN", "registry-login-value",
                "CODIQO_API_KEY", "codiqo-api-key-value");

        SecretRedaction.redact(document, environment);

        assertEquals(SecretRedaction.PLACEHOLDER + " and " + SecretRedaction.PLACEHOLDER, document.path("output").stringValue());
    }
    @Test
    void scrubsTheBase64FormAndValuesThatNeedEscaping() {
        String secret = "pa\"ss\\word-1234";
        ObjectNode document = MAPPER.createObjectNode()
                .put("out", "echo " + secret)
                .put("auth", "Basic " + Base64.getEncoder().encodeToString(secret.getBytes(StandardCharsets.UTF_8)));

        SecretRedaction.redact(document, Map.of("DB_PASSWORD", secret));

        assertEquals(MAPPER.createObjectNode().put("out", "echo ***").put("auth", "Basic ***"), document);
    }
    /** masking a password that is also a word of the code would have the agents review code that does not exist */
    @Test
    void aModelRequestLosesTheSecretsButKeepsOrdinaryWords() {
        ObjectNode request = MAPPER.createObjectNode().put("content", "db/postgres/Dao.java uses " + TOKEN + " and correcthorsebatterystaple");
        Map<String, String> environment = Map.of("POSTGRES_PASSWORD", "postgres", "GITHUB_TOKEN", TOKEN, "DB_PASSWORD", "correcthorsebatterystaple");

        byte[] redacted = SecretRedaction.redactModelRequest(MAPPER.writeValueAsBytes(request), environment);

        assertEquals(MAPPER.createObjectNode().put("content", "db/postgres/Dao.java uses *** and ***"), MAPPER.readTree(redacted));
    }
    /** the passwords of the user's settings are secrets though no variable holds them, in each form an agent may print them */
    @Test
    void aModelRequestLosesThePasswordsOfTheMavenSettings(@TempDir Path home) throws Exception {
        mavenSettings(home, "<settings><servers>\n<server>\n<id>r</id>\n<username>deployer</username>\n"
                + "<password>p&amp;ss/w0rd-1</password>\n</server>\n<server><password>${env.OTHER}</password></server></servers></settings>");
        Map<String, String> environment = SecretRedaction.withCredentialFiles(Map.of("PATH", "/usr/bin"), home);
        String basic = Base64.getEncoder().encodeToString("deployer:p&ss/w0rd-1".getBytes(StandardCharsets.UTF_8));

        assertEquals("12  <password>***</password>", modelReads("12  <password>p&amp;ss/w0rd-1</password>", environment));
        assertEquals("plain ***, in a URL ***, Basic ***", modelReads("plain p&ss/w0rd-1, in a URL p%26ss%2Fw0rd-1, Basic " + basic, environment));
        assertEquals("<server> <username>deployer</username> ${env.OTHER}", modelReads("<server> <username>deployer</username> ${env.OTHER}", environment));
        assertEquals(Map.of("PATH", "/usr/bin"), SecretRedaction.withCredentialFiles(Map.of("PATH", "/usr/bin"), home.resolve("absent")));
    }
    /** a token, and a password as the Base64 text npm keeps it in; a variable can hold a login under any name, and a registry's address is none */
    @Test
    void aModelRequestLosesTheRegistryLoginsOfTheNpmConfiguration(@TempDir Path home) throws Exception {
        String registry = "@shop:registry=https://npm.example.com/a/path/longer/than/forty/characters/";
        Files.writeString(home.resolve(".npmrc"), registry + "\n//npm.example.com/:_authToken=\"npm_0123456789abcdef\"\n"
                + "//npm.example.com/:_password=" + base64("p&ss/w0rd-1") + "\n//old.example.com/:_auth = " + base64("deployer:s3cret-word") + "\n"
                + "//ci.example.com/:_authToken=${REGISTRY_LOGIN}\n");
        Map<String, String> environment = SecretRedaction.withCredentialFiles(Map.of("REGISTRY_LOGIN", "job-login-value", "PATH", "/usr/bin"), home);

        assertEquals("token ***, passwords *** and ***, login ***",
                modelReads("token npm_0123456789abcdef, passwords p&ss/w0rd-1 and s3cret-word, login job-login-value", environment));
        assertEquals("_password=*** _auth = ***", modelReads("_password=" + base64("p&ss/w0rd-1") + " _auth = " + base64("deployer:s3cret-word"), environment));
        assertEquals(registry + " _authToken=${REGISTRY_LOGIN}", modelReads(registry + " _authToken=${REGISTRY_LOGIN}", environment));
        assertEquals(Set.of("REGISTRY_LOGIN", "CODIQO_NPMRC"), SecretRedaction.secretBearing(environment));
    }
    /** a proxy's password stands in its URL, a registry's user beside its password, and a variable holds what npm reads in its place */
    @Test
    void aModelRequestLosesEveryOtherCredentialOfTheNpmConfiguration(@TempDir Path home) throws Exception {
        Files.writeString(home.resolve(".npmrc"), "https-proxy=http://builder:pr%40xy-w0rd@proxy.example.com:3128\nproxy=http://builder:${PROXY_LOGIN}@proxy.example.com:3128\n"
                + "//npm.example.com/:username=deployer\n//npm.example.com/:_password=${REGISTRY_PASS}\n");
        Map<String, String> environment = SecretRedaction.withCredentialFiles(Map.of("PROXY_LOGIN", "pr0xy-l0gin", "REGISTRY_PASS", base64("p&ss/w0rd-1"), "PATH", "/usr/bin"), home);

        assertEquals("http://builder:***@proxy.example.com:3128, typed ***, then ***",
                modelReads("http://builder:pr%40xy-w0rd@proxy.example.com:3128, typed pr@xy-w0rd, then pr0xy-l0gin", environment));
        assertEquals("password ***, Basic ***", modelReads("password p&ss/w0rd-1, Basic " + base64("deployer:p&ss/w0rd-1"), environment));
        assertEquals(Set.of("PROXY_LOGIN", "REGISTRY_PASS", "CODIQO_NPMRC"), SecretRedaction.secretNames(environment));
    }
    /**
     * What a person types into the file: a comment that leaves a variable's brace open, a comment behind a token, a key in
     * quotes, a login that is switched off, a token in the place of a user and its password, and a token in quotes with the
     * sign that begins a comment. A proxy's password can hold the sign that ends it, whose first part is then no secret of
     * its own, the one that begins a query, or the one that ends a text in XML, in angle brackets too; its user can be an
     * e-mail address, a comment or a query can name one behind the host, pnpm takes the proxy without a scheme, and a variable
     * can hold all of it, a password with a comment's sign included. A template holds no password, only the name of an XML
     * element that the code under review may use.
     */
    @Test
    void aModelRequestLosesTheLoginsOfAnNpmConfigurationWrittenByHand(@TempDir Path home) throws Exception {
        Files.writeString(home.resolve(".npmrc"), """
                ; the job sets ${NPM_TOKEN
                //a.example.com/:_authToken=token-first;of the robot
                "//b.example.com/:_authToken" = token-second
                ; //c.example.com/:_authToken=token-third;of the robot
                //d.example.com/:_auth=%s
                //e.example.com/:_authToken="token#fifth"
                proxy=http://builder:frontend-app@home@proxy.example.com:3128
                proxy=http://builder@example.com:proxy-second@proxy.example.com:3128
                proxy=builder:proxy-third@proxy.example.com:3128
                proxy=http://builder:proxy<fourth@proxy.example.com:3128;ask@example.com
                proxy=${JOB_PROXY};ask@example.com
                proxy=http://builder:proxy-sixth@proxy.example.com?contact=ask@example.com
                proxy=http://builder:p@ss?seventh@proxy.example.com:3128
                proxy=http://builder:%%3Cproxy-8%%3E@proxy.example.com:3128
                ; proxy=http://<user>:<password>@proxy.example.com:3128
                cache=${HOME}/.npm
                """.formatted(base64("token-fourth")));
        Map<String, String> environment = SecretRedaction.withCredentialFiles(Map.of("JOB_PROXY", "http://builder:proxy;fifth@proxy.example.com", "PATH", "/usr/bin"), home);

        assertEquals("***, ***, ***, ***, ***", modelReads("token-first, token-second, token-third, token-fourth, token#fifth", environment));
        assertEquals("***, ***, ***, ***, ***, ***, ***, ***; import frontend-app; <password>",
                modelReads("frontend-app@home, proxy-second, proxy-third, proxy<fourth, proxy;fifth, proxy-sixth, p@ss?seventh, <proxy-8>; import frontend-app; <password>", environment));
    }
    /**
     * pnpm then takes the default behind the name, which can be a whole address or a part of a login, and which is a login
     * that the file holds even if the variable has a value. Without one the login is unknown, and neither its fixed part nor the line that names the
     * variable leaves the code under review.
     */
    @Test
    void aVariableOfTheNpmConfigurationCanHaveNoValue(@TempDir Path home) throws Exception {
        Files.writeString(home.resolve(".npmrc"), """
                //a.example.com/:_password=${ABSENT:-%s}
                //b.example.com/:_authToken=${ABSENT-default-second}
                //c.example.com/:_authToken=${PRESENT:-default-third};of the robot
                https-proxy=${PRESENT:-http://builder:default-fourth@proxy.example.com}
                //f.example.com/:_authToken=npm_${PRESENT:-default-sixth}
                //d.example.com/:_authToken=NpmToken.${ABSENT}
                //e.example.com/:_authToken=token-fifth;${ABSENT}
                """.formatted(base64("default-first")));
        Map<String, String> environment = SecretRedaction.withCredentialFiles(Map.of("PRESENT", "job-login-value", "PATH", "/usr/bin"), home);

        assertEquals("***, ***, ***, ***, ***, ***, ***",
                modelReads("default-first, default-second, default-third, default-fourth, job-login-value, token-fifth, default-sixth", environment));
        String code = "NpmToken.parse(text); //d.example.com/:_authToken=NpmToken.${ABSENT}";
        assertEquals(code, modelReads(code, environment));
    }
    /** GitHub's setup-node names a file of its own, and a login writes to that one or to the home directory's, whichever its tool knows */
    @ParameterizedTest
    @CsvSource({ "NPM_CONFIG_USERCONFIG, ~/ci.npmrc", "NPM_CONFIG_USERCONFIG, ${HOME}/ci.npmrc", "npm_config_userconfig, <home>/ci.npmrc" })
    void theNpmConfigurationIsTheFileTheEnvironmentNamesAndTheHomeDirectorysOwn(String variable, String named, @TempDir Path home) throws Exception {
        Files.writeString(home.resolve("ci.npmrc"), "//npm.example.com/:_authToken=npm_0123456789abcdef");
        Files.writeString(home.resolve(".npmrc"), "//old.example.com/:_authToken=npm_fedcba9876543210\n");

        Map<String, String> environment = SecretRedaction.withCredentialFiles(Map.of(variable, named.replace("<home>", home.toString()), "HOME", home.toString()), home);

        assertEquals("tokens *** and ***", modelReads("tokens npm_0123456789abcdef and npm_fedcba9876543210", environment));
    }
    /** masked as a whole, it would take the same line out of the repository's own configuration, which the agents review */
    @Test
    void anNpmConfigurationWithoutALoginIsNoSecret(@TempDir Path home) throws Exception {
        Files.writeString(home.resolve(".npmrc"), "save-exact=true\n");

        assertEquals("save-exact=true", modelReads("save-exact=true", SecretRedaction.withCredentialFiles(Map.of("PATH", "/usr/bin"), home)));
    }
    /** a tool call's arguments are JSON inside a string, a key is printed line by line, and a mixed-case password is no word */
    @Test
    void aModelRequestLosesEscapedMultiLineAndMixedCaseSecrets() {
        String keyLine = "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQC7";
        Map<String, String> environment = Map.of("DB_PASSWORD", "pa\"ss-word1", "SIGNING_SECRET", "-----BEGIN-----\n" + keyLine + "\n-----END-----\n", "API_TOKEN", "qWeRtYuIoPaS");

        assertEquals("{\"command\":\"login ***\"}", modelReads("{\"command\":\"login pa\\\"ss-word1\"}", environment));
        assertEquals("2: *** and ***", modelReads("2: " + keyLine + " and qWeRtYuIoPaS", environment));
    }
    /** a variable named like a secret can hold a directory, and masking it would break every path the agents read */
    @Test
    void aModelRequestKeepsThePathsOfThisMachine(@TempDir Path directory) {
        String path = directory + "/src/A.java";

        assertEquals(path, modelReads(path, Map.of("SECRETS_DIR", directory.toString())));
    }
    @Test
    void aVariableThatContainsASecretIsNamedWithTheOnesThatHoldIt() {
        Map<String, String> environment = Map.of("CI_JOB_TOKEN", TOKEN, "CI_REPOSITORY_URL", "https://ci:" + TOKEN + "@host/x.git", "PG_PASSWORD", "postgres", "IMAGE", "postgres:18");

        assertEquals(Set.of("CI_JOB_TOKEN", "CI_REPOSITORY_URL", "PG_PASSWORD"), SecretRedaction.secretBearing(environment));
    }
    /** each form Maven reads a credential from, while an example in a comment is no credential */
    @Test
    void everyCredentialOfTheMavenSettingsIsRead() {
        MavenSettingsSecrets settings = MavenSettingsSecrets.read("""
                \uFEFF<?xml version="1.0"?>
                <settings xsi:schemaLocation="x"><!-- <password>my-password</password> --><!-- &eacute; -->
                  <localRepository>/caf&eacute;</localRepository>
                  <servers>
                    <server><username>${env.NU}</username><password><!-- rotated -->p&#64;ss-one</password></server>
                    <server><password xml:space="preserve"><![CDATA[two</three]]></password><passphrase>${env.NEXUS_PASS}</passphrase></server>
                    <server><password>Ab1${x}Cd2</password><privateKey>${env.HOME}/.ssh/id_rsa</privateKey></server>
                    <server><configuration><httpHeaders>
                      <property><name>Authorization</name><value>Bearer tok-four</value></property>
                      <property><value>job-five</value><name>Job-Token</name></property>
                      <property><name>X-JFrog-Art-Api</name><value>art-seven</value></property>
                      <property><name>X-Auth</name><value>Bearer ${CI_AUTH}</value></property>
                      <property><name>Accept</name><value>application/json</value></property>
                    </httpHeaders></configuration></server>
                  </servers>
                  <profiles><profile><properties><gpg.passphrase>six-six</gpg.passphrase><vault.secretId>vault-eight</vault.secretId><bad.token>&#9999999;</bad.token><gpg.passphraseServerId>gpg.passphrase</gpg.passphraseServerId></properties></profile></profiles>
                </settings>
                """, Map.of("NU", "robot1"));

        assertEquals(Set.of("", "p&#64;ss-one", "p@ss-one", "<![CDATA[two</three]]>", "two</three", "Ab1${x}Cd2", "Bearer tok-four", "tok-four", "job-five", "six-six", "art-seven", "vault-eight", "&#9999999;"), settings.getValues());
        assertEquals(Set.of("NEXUS_PASS", "x", "CI_AUTH"), settings.getVariables());
        assertEquals(Set.of("robot1"), settings.getUsernames());
    }
    /** a mirror's URL can carry its password, which no element's name gives away */
    @Test
    void thePasswordInAUrlOfTheMavenSettingsIsRead() {
        MavenSettingsSecrets settings = MavenSettingsSecrets.read("""
                <settings><mirrors>
                  <mirror><url>https://mirror-user:url%40pass+1@repo.example.com/maven</url></mirror>
                  <mirror><url>https://bot:50%off@repo.example.com/maven</url></mirror>
                  <mirror><url>https://bot:raw@sign&#38;1@repo.example.com/maven</url></mirror>
                  <mirror><url>https://bot:asked-1@repo.example.com?contact=bot@example.com</url></mirror>
                  <mirror><url>https://robot@example.com:mailed-1@repo.example.com/maven</url></mirror>
                  <mirror><url>https://bot:${env.MIRROR_PW}@repo.example.com:8443/maven</url></mirror>
                  <mirror><url>https://repo.example.com:8443/@scope/maven</url></mirror>
                </mirrors></settings>
                """, Map.of());

        assertEquals(Set.of("", "url%40pass+1", "url@pass+1", "50%off", "raw@sign&#38;1", "raw@sign&1", "asked-1", "asked-1@repo.example.com?contact=bot", "mailed-1"), settings.getValues());
        assertEquals(Set.of("MIRROR_PW"), settings.getVariables());
        assertEquals(Set.of("mirror-user", "bot", "robot@example.com"), settings.getUsernames());
    }
    /** a short password that mixes both cases and digits is masked, and a variable that contains it does not reach the agents */
    @Test
    void aShortMixedPasswordIsASecret() {
        Map<String, String> environment = Map.of("NEXUS_PASSWORD", "A1b2C3d", "CI_REPOSITORY_URL", "https://ci:A1b2C3d@repo.example.com/x.git", "DB_PASSWORD", "test12");

        assertEquals("<password>***</password> test12", modelReads("<password>A1b2C3d</password> test12", environment));
        assertEquals(Set.of("NEXUS_PASSWORD", "CI_REPOSITORY_URL", "DB_PASSWORD"), SecretRedaction.secretBearing(environment));
    }
    /** a file in the place of a credential, named by the home directory, does not take the agents' home away */
    @Test
    void theHomeDirectoryIsNeverASecret() {
        Map<String, String> environment = Map.of("HOME", "/home/runner", "CODIQO_SETTINGS_XML", "<settings><password>${env.HOME}/x</password></settings>");

        assertEquals(Set.of("CODIQO_SETTINGS_XML"), SecretRedaction.secretBearing(environment));
    }
    /** the settings say that a variable holds a credential even when its own name does not */
    @Test
    void aVariableTheMavenSettingsReadACredentialFromIsASecret(@TempDir Path home) throws Exception {
        mavenSettings(home, "<settings><password>${env.NEXUS_PASS}</password></settings>");
        Map<String, String> environment = SecretRedaction.withCredentialFiles(Map.of("NEXUS_PASS", "s3cret-value", "PATH", "/usr/bin"), home);

        assertEquals("login ***", modelReads("login s3cret-value", environment));
        assertEquals(Set.of("NEXUS_PASS", "CODIQO_SETTINGS_XML"), SecretRedaction.secretBearing(environment));
    }
    /** Docker creates a directory where a mounted file is missing, and failing over it would halt the project */
    @Test
    void aDirectoryInPlaceOfTheMavenSettingsHoldsNone(@TempDir Path home) throws Exception {
        Files.createDirectories(home.resolve(".m2").resolve("settings.xml"));

        assertEquals(Map.of("PATH", "/usr/bin"), SecretRedaction.withCredentialFiles(Map.of("PATH", "/usr/bin"), home));
    }
    /** masking what only points to a secret would have the agents review paths that do not exist, in a shell without its PATH */
    @Test
    void whatOnlyPointsToASecretStays() {
        Map<String, String> environment = Map.of("AWS_SECRET_NAME", "order-service", "SECRETS_DIR", "src/main/resources", "APP_PASSWORD", "test-user", "PATH", "/ws/test-user/bin");

        assertEquals("src/main/resources/order-service/A.java", modelReads("src/main/resources/order-service/A.java", environment));
        assertEquals(Set.of("APP_PASSWORD"), SecretRedaction.secretBearing(environment));
    }
    /** a service account's key is one escaped line in its variable and several once printed; a short password is masked where Basic auth encodes it */
    @Test
    void aModelRequestLosesKeysInsideJsonAndUriEncodedSecrets() {
        String keyLine = "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQC7";
        Map<String, String> environment = Map.of("GCP_CREDENTIALS", "{\"private_key\":\"-----BEGIN-----\\n" + keyLine + "\\n-----END-----\"}", "DB_PASSWORD", "pa!ss@word-1", "PIN_TOKEN", "abc123");

        assertEquals("3: *** pwd=*** ***", modelReads("3: " + keyLine + " pwd=pa!ss%40word-1 " + Base64.getEncoder().encodeToString("abc123".getBytes(StandardCharsets.UTF_8)), environment));
    }
    private static void mavenSettings(Path home, String settings) throws IOException {
        Files.writeString(Files.createDirectories(home.resolve(".m2")).resolve("settings.xml"), settings);
    }
    private static String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
    private static String modelReads(String content, Map<String, String> environment) {
        return MAPPER.readTree(SecretRedaction.redactModelRequest(MAPPER.writeValueAsBytes(MAPPER.createObjectNode().put("content", content)), environment)).path("content").stringValue();
    }
    @Test
    void namesTheVariablesThatHoldASecret() {
        Map<String, String> environment = Map.of("HOME", "/home/runner", "some_api_key", "k", "CODIQO_SETTINGS_XML", "x", "REGISTRY_LOGIN", "y",
                SecretRedaction.REDACT_NAMES_VARIABLE, "REGISTRY_LOGIN,ABSENT");

        assertEquals(Set.of("some_api_key", "CODIQO_SETTINGS_XML", "REGISTRY_LOGIN"), SecretRedaction.secretNames(environment));
    }
    @Test
    void leavesOrdinaryVariablesShortValuesAndOtherTypesAlone() {
        ObjectNode document = MAPPER.createObjectNode().put("home", "/home/runner").put("key", "abc").put("tokens", 42);
        ObjectNode before = document.deepCopy();

        SecretRedaction.redact(document, Map.of("HOME", "/home/runner", "SOME_TOKEN", "abc"));

        assertEquals(before, document);
    }
}
