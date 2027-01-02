package io.codiqo.submit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.Lists;
import com.sun.net.httpserver.HttpServer;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.core.logging.SlfLogFactory;
import io.codiqo.submit.auth.ApiKeyCredential;
import io.netty.handler.codec.http.HttpResponseStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** the switch that keeps a project's source at home, read alike for Maven, Gradle and Node */
class CodiqoAccessTest {
    private static final String PROJECT = "com.example:app";
    private static final Optional<String> KEY = Optional.of(StringUtils.repeat('k', 32));
    private static final Log LOG = new SlfLogFactory().getLogger(CodiqoAccess.class);

    @ParameterizedTest
    @CsvSource({ "true, true", "yes, true", "' on ', true", "TRUE, true", "false, false", "no, false", "off, false" })
    void aWordThatSaysItDecides(String text, boolean hidden) {
        assertEquals(hidden, access("http://127.0.0.1:1", Optional.of(text), KEY).server(new RunArgs(), PROJECT).hidesSource());
    }
    @Test
    void aSwitchNobodyGaveHidesNothing() {
        assertEquals(false, access("http://127.0.0.1:1", Optional.empty(), KEY).server(new RunArgs(), PROJECT).hidesSource());
    }
    @ParameterizedTest
    @ValueSource(strings = { "ture", "", " ", "${env.HIDE_SOURCE}" })
    void aTextThatSaysNeitherIsRefusedBeforeAnythingIsSent(String text) {
        CodiqoAccess access = access("http://127.0.0.1:1", Optional.of(text), KEY);

        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> access.server(new RunArgs(), PROJECT));

        assertTrue(err.getMessage().startsWith("codiqo.sourceHidden='" + text + "'"), err.getMessage());
    }
    @Test
    void aHiddenRunNeedsItsKey() {
        CodiqoAccess access = access("http://127.0.0.1:1", Optional.of("true"), Optional.empty());

        assertThrows(IllegalArgumentException.class, () -> access.server(new RunArgs(), PROJECT));
    }
    /** a lost halt makes the next scheduled run pay for the same review again, so neither a switch nor a key can lose it */
    @ParameterizedTest
    @CsvSource(nullValues = "none", value = { "none, false", "false, false", "true, true", "ture, true", "'', true" })
    void aHaltIsRecordedWhateverTheSwitchSays(String text, boolean hidden) throws Exception {
        List<JsonNode> halts = Lists.newCopyOnWriteArrayList();
        HttpServer api = HttpServer.create(new InetSocketAddress(RunArgs.LOOPBACK_HOST, 0), 0);
        api.createContext("/api/v1/projects/" + PROJECT + "/halt", exchange -> {
            halts.add(JsonMapper.shared().readTree(exchange.getRequestBody().readAllBytes()));
            exchange.sendResponseHeaders(HttpResponseStatus.NO_CONTENT.code(), -1);
            exchange.close();
        });
        api.start();
        try {
            CodiqoAccess access = access(String.format("http://%s:%d", RunArgs.LOOPBACK_HOST, api.getAddress().getPort()), Optional.ofNullable(text), Optional.empty());

            assertTrue(access.halt(new RunArgs(), PROJECT, StringUtils.repeat('a', 40), "deadline reached", "Killed: 9"));
        } finally {
            api.stop(0);
        }

        assertEquals(1, halts.size());
        assertEquals("deadline reached", halts.getFirst().path("reason").asString());
        assertEquals(hidden ? StringUtils.EMPTY : "Killed: 9", halts.getFirst().path("detail").asString(StringUtils.EMPTY));
        assertEquals(hidden, halts.getFirst().path("sourceHidden").asBoolean(false));
    }
    @Test
    void aHaltWithoutALoginFailsWithItsReason() {
        CodiqoAccess access = new CodiqoAccess("http://127.0.0.1:1", RunArgs.DEFAULT_RESOURCE_URL, () -> {
            throw new IOException("no login");
        }, Optional.empty(), Optional.empty(), LOG);

        IOException err = assertThrows(IOException.class, () -> access.halt(new RunArgs(), PROJECT, StringUtils.repeat('a', 40), "deadline reached", StringUtils.EMPTY));

        assertEquals("no login", err.getMessage());
    }
    /** Gradle's daemon has read the variable by now, and what a secret holds is not codiqo's to interpret */
    @Test
    void aKeyThatLooksLikeAVariableIsStillTheKey() {
        assertTrue(access("http://127.0.0.1:1", Optional.of("true"), Optional.of("env:" + KEY.orElseThrow())).server(new RunArgs(), PROJECT).hidesSource());
    }
    private static CodiqoAccess access(String apiUrl, Optional<String> sourceHidden, Optional<String> key) {
        return new CodiqoAccess(apiUrl, RunArgs.DEFAULT_RESOURCE_URL, () -> new ApiKeyCredential("test-api-key"), sourceHidden, key, LOG);
    }
}
