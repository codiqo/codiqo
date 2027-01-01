package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import io.codiqo.api.RunArgs;
import io.codiqo.cli.ToolPins.Pin;
import io.codiqo.core.logging.SlfLogFactory;
import io.codiqo.node.NodeDistributions;
import io.codiqo.node.Release;
import io.codiqo.util.Fetch;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ToolchainTest {
    private static final LocalDate COMMITTED = LocalDate.of(2024, 6, 1);
    /** asked for the newest version in a range, this Node finds one for npm 10 only */
    private static final String FINDS_NPM_10 = """
            case "$(cat)" in
              *'"range":"10'*) echo 10.7.0 ;;
            esac
            """;

    /** one for all, since the ranges are read by the npm of a real Node release, which takes a second to unpack */
    @TempDir
    private static Path tools;

    @TempDir
    private Path root;

    @ParameterizedTest
    @CsvSource({
            "node, 22.2.0", "latest, 22.2.0", "22, 22.2.0",
            "lts, 20.14.0", "lts/*, 20.14.0", "lts-hydrogen, 18.20.3", "lts/Hydrogen, 18.20.3", ">=18, 20.14.0" })
    void aNodeIsTheOneItsNameMeantWhenTheCommitWasMade(String written, String version) throws IOException {
        ToolPins pins = new ToolPins(Optional.of(new Pin("node", written, ".nvmrc")), new Pin("npm", StringUtils.EMPTY, "the Node release"), Optional.empty(), "*");

        try (Fetch fetch = new Fetch(new RunArgs())) {
            assertEquals(version, Toolchain.nodeVersion(pins, COMMITTED, new Released(fetch)));
        }
    }
    @ParameterizedTest
    @CsvSource({ "22.2.0, 11.0.0", "20.14.0, 10.9.0", "16.20.2, 9.0.0" })
    void aPackageManagerIsTheNewestThatRunsOnTheCommitsNode(String node, String version) throws IOException {
        assertEquals(version, pnpm(">=9", "*", node));
    }
    /** pnpm stops with ERR_PNPM_UNSUPPORTED_ENGINE when it is none of them, and the commit would be scored without its tests */
    @ParameterizedTest
    @CsvSource({ ">=8, 11.0.0", "10, 10.9.0", "^8 || ^9, 9.0.0", "9 - 10, 10.9.0" })
    void aPackageManagerIsOneTheProjectsEnginesAdmit(String engines, String version) throws IOException {
        assertEquals(version, pnpm(">=9", engines, "22.2.0"));
    }
    @Test
    void enginesThatAdmitNoReleaseWhichReadsTheLockfileAreTheCommitsMistake() {
        assertThrows(IllegalArgumentException.class, () -> pnpm(">=9", "^8", "22.2.0"));
    }
    /** whatever Node it asks for, as every version that is written out */
    @Test
    void aPrereleaseIsUsedWhenItIsPinned() throws IOException {
        assertEquals("12.0.0-rc.1", pnpm("12.0.0-rc.1", "*", "20.14.0"));
        assertEquals("12.0.0-rc.1", pnpm("^12.0.0-rc.0", ">=9", "22.2.0"), "and by a range that names one, with engines that do not");
    }
    @Test
    void aPackageManagerIsLaidOutAsNpmInstallsIt() throws IOException {
        String program = "@pnpm/exe." + NodeDistributions.platform(LocalRegistry.NODE);
        try (LocalRegistry registry = new LocalRegistry(root.resolve("registry"), StringUtils.EMPTY)) {
            registry.publish("pnpm", "9.0.0", "{\"bin\": {\"pnpm\": \"bin/pnpm.cjs\"}}", "bin/pnpm.cjs");
            registry.publish("pnpm", "12.0.0", "{\"bin\": {\"pnpm\": \"pnpm\"}, \"optionalDependencies\": {\"" + program + "\": \"12.0.0\"}}", "bin/pnpm.mjs");
            registry.publish(program, "12.0.0", "{}", "pnpm");

            List<String> older = install(registry, "pnpm", "9.0.0", Optional.empty()).getPackageManagerCommand();
            assertEquals(List.of(root + "/9.0.0/node-" + LocalRegistry.NODE + "/bin/node", root + "/9.0.0/node_modules/pnpm/bin/pnpm.cjs"), older);

            List<String> newer = install(registry, "pnpm", "12.0.0", Optional.empty()).getPackageManagerCommand();
            assertEquals(root + "/12.0.0/node_modules/pnpm/bin/pnpm.mjs", newer.getLast());
            assertTrue(Files.isRegularFile(root.resolve("12.0.0/node_modules").resolve(program).resolve("pnpm")), "the script looks its program up as a package beside its own");
        }
    }
    @Test
    void theNpmThatComesWithTheNodeIsUsedWhenItSuits() throws IOException {
        try (LocalRegistry registry = new LocalRegistry(root.resolve("registry"), FINDS_NPM_10)) {
            registry.publish("npm", "9.0.0", "{\"bin\": {\"npm\": \"bin/npm-cli.js\"}}", "bin/npm-cli.js");
            registry.publish("pnpm", "10.7.0", "{\"bin\": {\"pnpm\": \"bin/pnpm.cjs\"}}", "bin/pnpm.cjs");

            Toolchain carried = install(registry, "npm", "10", Optional.empty());
            assertEquals("10.7.0", carried.getPackageManagerVersion());
            assertEquals(root + "/10/node-" + LocalRegistry.NODE + "/lib/node_modules/npm/bin/npm-cli.js", carried.getPackageManagerCommand().getLast());

            Toolchain another = install(registry, "npm", "9.0.0", Optional.empty());
            assertEquals("9.0.0", another.getPackageManagerVersion());
            assertEquals(root + "/9.0.0/node_modules/npm/bin/npm-cli.js", another.getPackageManagerCommand().getLast());

            Toolchain sameNumber = install(registry, "pnpm", "10.7.0", Optional.empty());
            assertEquals(root + "/10.7.0/node_modules/pnpm/bin/pnpm.cjs", sameNumber.getPackageManagerCommand().getLast());
        }
    }
    @Test
    void anArchiveOtherThanThePinnedIsTheCommitsMistake() throws IOException {
        try (LocalRegistry registry = new LocalRegistry(root.resolve("registry"), FINDS_NPM_10)) {
            registry.publish("pnpm", "9.0.0", "{\"bin\": {\"pnpm\": \"bin/pnpm.cjs\"}}", "bin/pnpm.cjs");
            registry.publish("npm", "10.7.0", "{\"bin\": {\"npm\": \"bin/npm-cli.js\"}}", "bin/npm-cli.js");

            assertThrows(IllegalArgumentException.class, () -> install(registry, "pnpm", "9.0.0", Optional.of("sha512.abc")));
            assertThrows(IllegalArgumentException.class, () -> install(registry, "npm", "10.7.0", Optional.of("sha512.abc")), "the one that comes with the Node was never compared");
        }
    }
    private Toolchain install(LocalRegistry registry, String manager, String version, Optional<String> digest) throws IOException {
        ToolPins pins = new ToolPins(Optional.of(new Pin("node", LocalRegistry.NODE, ".nvmrc")), new Pin(manager, version, "package.json packageManager"), digest, "*");
        return Toolchain.install(pins, COMMITTED, new File(root.toFile(), version), new SlfLogFactory(), registry);
    }
    private static String pnpm(String version, String engines, String node) throws IOException {
        ToolPins pins = new ToolPins(Optional.empty(), new Pin("pnpm", version, "pnpm-lock.yaml"), Optional.empty(), engines);
        try (Fetch fetch = new Fetch(new RunArgs())) {
            return Toolchain.managerRelease(pins, node, COMMITTED, new Released(fetch)).get("version").asString();
        }
    }

    /** what was out on that day: Node 22 for some weeks, and without the long-term support its line got in October */
    private static final class Released extends NodeDistributions {
        private Released(Fetch fetch) {
            super(new SlfLogFactory(), fetch, tools);
        }
        @Override
        public List<Release> releasedBy(LocalDate day) {
            return List.of(
                    new Release("20.14.0", LocalDate.of(2024, 5, 28), "Iron"),
                    new Release("18.20.3", LocalDate.of(2024, 5, 20), "Hydrogen"),
                    new Release("22.2.0", LocalDate.of(2024, 5, 15), StringUtils.EMPTY));
        }
        @Override
        public JsonNode published(String address) {
            return JsonMapper.shared().readTree("""
                    {"versions": {
                      "9.0.0": {"version": "9.0.0"},
                      "10.9.0": {"version": "10.9.0", "engines": {"node": ">=18"}},
                      "11.0.0": {"version": "11.0.0", "engines": {"node": ">=22"}},
                      "11.1.0": {"version": "11.1.0", "engines": {"node": ">=22"}},
                      "12.0.0-rc.1": {"version": "12.0.0-rc.1", "engines": {"node": ">=22"}}},
                    "time": {
                      "9.0.0": "2023-01-01T10:00:00.000Z", "10.9.0": "2024-01-01T10:00:00.000Z",
                      "11.0.0": "2024-06-01T10:00:00.000Z", "11.1.0": "2024-06-02T10:00:00.000Z",
                      "12.0.0-rc.1": "2024-05-01T10:00:00.000Z"}}
                    """);
        }
    }
}
