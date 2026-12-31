package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import io.codiqo.api.RunArgs;
import io.codiqo.cli.ToolPins.Pin;
import io.codiqo.core.logging.SlfLogFactory;
import io.codiqo.node.NodeDistributions;
import io.codiqo.node.Release;
import io.codiqo.util.Fetch;

class ToolchainTest {
    private static final LocalDate COMMITTED = LocalDate.of(2024, 6, 1);

    @ParameterizedTest
    @CsvSource({
            "node, 22.2.0", "latest, 22.2.0", "22, 22.2.0",
            "lts, 20.14.0", "lts/*, 20.14.0", "lts-hydrogen, 18.20.3", "lts/Hydrogen, 18.20.3", ">=18, 20.14.0" })
    void aNodeIsTheOneItsNameMeantWhenTheCommitWasMade(String written, String version) throws IOException {
        ToolPins pins = new ToolPins(Optional.of(new Pin("node", written, ".nvmrc")), new Pin("npm", StringUtils.EMPTY, "the Node release"), Optional.empty());

        try (Fetch fetch = new Fetch(new RunArgs())) {
            assertEquals(version, Toolchain.nodeVersion(pins, COMMITTED, new Released(fetch)));
        }
    }

    /** what was out on that day: Node 22 for some weeks, and without the long-term support its line got in October */
    private static final class Released extends NodeDistributions {
        private Released(Fetch fetch) {
            super(new SlfLogFactory(), fetch);
        }
        @Override
        public List<Release> releasedBy(LocalDate day) {
            return List.of(
                    new Release("20.14.0", LocalDate.of(2024, 5, 28), "Iron"),
                    new Release("18.20.3", LocalDate.of(2024, 5, 20), "Hydrogen"),
                    new Release("22.2.0", LocalDate.of(2024, 5, 15), StringUtils.EMPTY));
        }
    }
}
