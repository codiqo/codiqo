package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.json.JsonMapper;

class PackageChecksTest {
    @Test
    void aRouteDirectoryIsNoPattern() {
        assertEquals("app/\\[locale\\]/\\(pages\\)/page.tsx", PackageChecks.literally(Path.of("app/[locale]/(pages)/page.tsx")));
        assertEquals("src/index.ts", PackageChecks.literally(Path.of("src/index.ts")));
    }
    @Test
    void aTestFileIsNamedByItsPathInTheRepository(@TempDir File directory) throws Exception {
        String results = """
                {"numTotalTests":1,"numFailedTests":0,"testResults":[
                  {"name":"/clone/app/a.test.ts","status":"failed","message":"no such import","assertionResults":[]},
                  {"name":"/clone/app/b.test.ts","status":"passed","assertionResults":[{"fullName":"strips \\u0000\\u001b[31m","status":"passed","duration":1}]}]}
                """;
        File report = new File(directory, "TEST-app.xml");
        PackageChecks.writeJunit(new File("/clone"), JsonMapper.shared().readTree(results), report);

        String xml = Files.readString(report.toPath());
        assertTrue(xml.contains("classname=\"app/a.test.ts\""), xml);
        assertTrue(xml.contains("classname=\"app/b.test.ts\""), xml);
        assertTrue(xml.contains("name=\"strips \""), "a control character would make the whole report unreadable: " + xml);
        assertTrue(xml.contains("tests=\"2\"") && xml.contains("errors=\"1\""), xml);
    }
}
