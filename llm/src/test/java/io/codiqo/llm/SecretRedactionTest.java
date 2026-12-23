package io.codiqo.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
        Path settings = Files.writeString(home.resolve("settings.xml"), "<settings><servers>\n<server>\n<id>r</id>\n<username>deployer</username>\n"
                + "<password>p&amp;ss/w0rd-1</password>\n</server>\n<server><password>${env.OTHER}</password></server></servers></settings>");
        Map<String, String> environment = SecretRedaction.environment(Map.of("PATH", "/usr/bin"), settings);
        String basic = Base64.getEncoder().encodeToString("deployer:p&ss/w0rd-1".getBytes(StandardCharsets.UTF_8));

        assertEquals("12  <password>***</password>", modelReads("12  <password>p&amp;ss/w0rd-1</password>", environment));
        assertEquals("plain ***, in a URL ***, Basic ***", modelReads("plain p&ss/w0rd-1, in a URL p%26ss%2Fw0rd-1, Basic " + basic, environment));
        assertEquals("<server> <username>deployer</username> ${env.OTHER}", modelReads("<server> <username>deployer</username> ${env.OTHER}", environment));
        assertEquals(Map.of("PATH", "/usr/bin"), SecretRedaction.environment(Map.of("PATH", "/usr/bin"), home.resolve("absent.xml")));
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
