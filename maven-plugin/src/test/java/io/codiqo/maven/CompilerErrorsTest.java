package io.codiqo.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.Lists;

import io.codiqo.client.model.CompileErrorModel;
import io.codiqo.submit.outcome.CompileFailure;
import io.codiqo.submit.outcome.ModuleBuild;

class CompilerErrorsTest {
    private static final String API = "api/src/main/java/demo/api/Api.java";
    private static final String MISSING_SYMBOL = "cannot find symbol\nsymbol:   variable identity\nlocation: class demo.api.Api";
    /** the errors still go to the server, which compares a later commit's with them, but the commit cannot be held */
    private static final CompileFailure UNCOMPILED = new CompileFailure(List.of(error(API, 5, 16, MISSING_SYMBOL)), false);
    private static final String TYPES = "incompatible types: java.lang.String cannot be converted to int";

    @TempDir
    Path workTree;

    @TempDir
    Path elsewhere;

    private Git git;

    /**
     * The reactor of a real broken build: the root parent and four modules, {@code api} depending on {@code core} and
     * {@code web} on {@code api}. {@code api} fails to compile, so Maven never builds {@code web}.
     */
    @BeforeEach
    void setUp() throws IOException, GitAPIException {
        write("pom.xml", "<project/>");
        write("README.md", "# demo");
        write("core/pom.xml", "<project/>");
        write("core/src/main/java/demo/core/Core.java", "class Core {}");
        write("other/pom.xml", "<project/>");
        write("other/src/main/java/demo/other/Other.java", "class Other {}");
        write("other/src/main/resources/app.yml", "a: 1");
        write("api/pom.xml", "<project/>");
        write(API, "class Api {}");
        write("api/src/test/java/demo/api/ApiTest.java", "class ApiTest {}");
        write("web/pom.xml", "<project/>");
        write("web/src/main/java/demo/web/Web.java", "class Web {}");
        write("bom/pom.xml", "<project/>");
        write("twin/pom.xml", "<project/>");

        git = Git.init().setDirectory(workTree.toFile()).call();
        commit();
    }
    @AfterEach
    void tearDown() {
        git.close();
    }
    /** maven-compiler-plugin 3.16.0's list, as {@code CompilationFailureException} carried it out of a real broken build */
    @Test
    void readsEachErrorWithTheLinesJavacPrintsBelowIt() throws IOException {
        String messages = workTree.resolve(API) + ":[5,16] cannot find symbol\n  symbol:   variable identity\n  location: class demo.api.Api\n"
                + workTree.resolve(API) + ":[8] " + TYPES + StringUtils.LF;

        assertEquals(Optional.of(List.of(error(API, 5, 16, MISSING_SYMBOL), new CompileErrorModel().path(API).line(8).message(TYPES))),
                CompilerErrors.parse(messages, workTree.toRealPath()));
    }
    @Test
    void anErrorTheListCannotPlaceInTheWorkTreeSendsNone() throws IOException {
        Path outside = Files.writeString(elsewhere.resolve("Generated.java"), "class Generated {}");
        String placed = workTree.resolve(API) + ":[5,16] cannot find symbol\n";

        assertEquals(Optional.empty(), CompilerErrors.parse(placed + "warnings found and -Werror specified\n", workTree.toRealPath()), "an error in no file");
        assertEquals(Optional.empty(), CompilerErrors.parse(placed + outside + ":[1,1] " + TYPES, workTree.toRealPath()), "a file outside the work tree");
        assertEquals(Optional.empty(), CompilerErrors.parse("  symbol:   variable identity\n" + placed, workTree.toRealPath()), "a detail line before any error");
        assertEquals(Optional.empty(), CompilerErrors.parse(StringUtils.EMPTY, workTree.toRealPath()), "a module that failed on anything else");
        assertEquals(Optional.empty(), CompilerErrors.parse("/w/A\u0000.java:[1,1] " + TYPES, workTree.toRealPath()), "no path on this file system");
        assertEquals(Optional.empty(), CompilerErrors.parse(workTree.resolve(API) + ":[9999999999,1] " + TYPES, workTree.toRealPath()), "no line javac reports");
    }
    @Test
    void aColumnJavacNeverReportsIsLeftOut() throws IOException {
        assertEquals(Optional.of(List.of(new CompileErrorModel().path(API).line(1).message(TYPES))),
                CompilerErrors.parse(workTree.resolve(API) + ":[1,9999999999] " + TYPES, workTree.toRealPath()));
    }
    @Test
    void aCommitNoFailedOrUnbuiltModuleCanSeeCompiled() throws IOException, GitAPIException {
        write("other/src/main/java/demo/other/Other.java", "class Other { int x; }");
        write("other/src/main/resources/app.yml", "a: 2");

        assertEquals(new CompileFailure(List.of(error(API, 5, 16, MISSING_SYMBOL)), true), checked(modules(), commit()));
    }
    @Test
    void aChangeAFailedOrUnbuiltModuleCanSeeDidNotCompile() throws IOException, GitAPIException {
        write("core/src/main/java/demo/core/Core.java", "class Core { int x; }");
        assertEquals(UNCOMPILED, checked(modules(), commit()), "api, which failed, and web, never built, depend on core");

        write("pom.xml", "<project><!-- managed versions --></project>");
        assertEquals(UNCOMPILED, checked(modules(), commit()), "every module inherits from the root");

        write("README.md", "# demo, documented");
        assertEquals(UNCOMPILED, checked(modules(), commit()), "a file no nested module holds, as .mvn/ and lombok.config, can be read by any module");

        write("api/src/test/java/demo/api/ApiTest.java", "class ApiTest { int x; }");
        assertEquals(UNCOMPILED, checked(modules(), commit()), "the failed module's tests never compiled");

        write("web/src/main/resources/openapi.yaml", "openapi: 3.1.0");
        assertEquals(UNCOMPILED, checked(modules(), commit()), "anything in an unbuilt module's directory can feed its build");

        write("bom/pom.xml", "<project><!-- a managed version --></project>");
        assertEquals(UNCOMPILED, checked(modules(), commit()), "a BOM is imported where the reactor graph shows no edge");
    }
    @Test
    void aModuleThatCompilesTheChangedFileFromItsOwnSourceRootSeesIt() throws IOException, GitAPIException {
        write("other/src/main/java/demo/other/Other.java", "class Other { int x; }");
        List<ReactorBuild.Module> modules = modules();
        modules.add(new ReactorBuild.Module("demo:twin:1", workTree.resolve("twin").toString(), workTree.resolve("twin/pom.xml").toString(), "jar",
                List.of(workTree.resolve("twin/../other/src/main/java").toString()), List.of(), ModuleBuild.Result.NOT_BUILT, StringUtils.EMPTY));

        assertEquals(UNCOMPILED, checked(modules, commit()));
    }
    @Test
    void aModuleSharingTheChangedModulesDirectorySeesIt() throws IOException, GitAPIException {
        write("other/src/main/java/demo/other/Other.java", "class Other { int x; }");
        List<ReactorBuild.Module> modules = modules();
        modules.add(module("demo:other-jakarta:1", "other", "jar", List.of(), ModuleBuild.Result.NOT_BUILT, StringUtils.EMPTY));

        assertEquals(UNCOMPILED, checked(modules, commit()));
    }
    @Test
    void aFileMovedOutOfAFailedModuleIsSeenWhereItWas() throws IOException, GitAPIException {
        git.getRepository().getConfig().setBoolean("diff", null, "renames", true);
        write("api/src/main/java/demo/api/Identity.java", "class Identity { int id; }");
        commit();
        git.rm().addFilepattern("api/src/main/java/demo/api/Identity.java").call();
        write("other/src/main/java/demo/other/Identity.java", "class Identity { int id; }");

        assertEquals(UNCOMPILED, checked(modules(), commit()), "api, which failed, may have used what moved out of it");
    }
    @Test
    void aModuleThatReadsTheChangedFileFromOutsideItsDirectorySeesIt() throws IOException, GitAPIException {
        write("other/src/main/resources/openapi.yaml", "openapi: 3.1.0");
        List<ReactorBuild.Module> modules = modules();
        modules.add(new ReactorBuild.Module("demo:client:1", workTree.resolve("twin").toString(), workTree.resolve("twin/pom.xml").toString(), "jar",
                List.of(workTree.resolve("other/src/main/resources").toString()), List.of(), ModuleBuild.Result.NOT_BUILT, StringUtils.EMPTY));

        assertEquals(UNCOMPILED, checked(modules, commit()), "a generator of a module the build never reached reads its sibling's spec");
    }
    /** client compiles what other's build generates from the spec, so a change to the spec reaches client's compile */
    @Test
    void aModuleReadingASiblingsBuildOutputConsumesTheSibling() throws IOException, GitAPIException {
        write("other/src/main/resources/openapi.yaml", "openapi: 3.1.0");
        List<ReactorBuild.Module> modules = modules();
        modules.add(new ReactorBuild.Module("demo:client:1", workTree.resolve("twin").toString(), workTree.resolve("twin/pom.xml").toString(), "jar",
                List.of(workTree.resolve("other/target/generated-sources/openapi").toString()), List.of(), ModuleBuild.Result.NOT_BUILT, StringUtils.EMPTY));

        assertEquals(UNCOMPILED, checked(modules, commit()));
    }
    /** Maven 4 packages a BOM as {@code bom}, and a module importing it has no edge to it in the reactor graph */
    @Test
    void aBomPackagedAsBomIsSeenByEveryModule() throws IOException, GitAPIException {
        write("bom/pom.xml", "<project><!-- a managed version --></project>");
        List<ReactorBuild.Module> modules = modules();
        modules.set(5, module("demo:bom:1", "bom", "bom", List.of(), ModuleBuild.Result.SUCCEEDED, StringUtils.EMPTY));

        assertEquals(UNCOMPILED, checked(modules, commit()));
    }
    /** a coverage {@code report-aggregate} module depends on every module, and is never built once one fails */
    @Test
    void aPomModuleThatWasNotBuiltHidesNothing() throws IOException, GitAPIException {
        write("other/src/main/java/demo/other/Other.java", "class Other { int x; }");
        List<ReactorBuild.Module> modules = modules();
        modules.set(2, module("demo:other:1", "other", "jar", List.of("demo:coverage:1"), ModuleBuild.Result.SUCCEEDED, StringUtils.EMPTY));
        modules.add(module("demo:coverage:1", "coverage", "pom", List.of(), ModuleBuild.Result.NOT_BUILT, StringUtils.EMPTY));

        assertEquals(new CompileFailure(List.of(error(API, 5, 16, MISSING_SYMBOL)), true), checked(modules, commit()));
    }
    /**
     * A pom module can bind a compiler itself: one that failed, or whose compiler could not fail, hides what it did not
     * compile, as any module does. Only other's file changes, so other's pom dependent is the one module that decides.
     */
    @Test
    void aPomModuleThatFailedOrCouldNotFailHidesWhatItSees() throws IOException, GitAPIException {
        write("gen/src/main/java/demo/gen/Gen.java", "class Gen {}");
        commit();
        write("other/src/main/java/demo/other/Other.java", "class Other { int x; }");
        RevCommit commit = commit();
        String failed = workTree.resolve("gen/src/main/java/demo/gen/Gen.java") + ":[1,7] " + TYPES + StringUtils.LF;

        List<ReactorBuild.Module> withFailedPom = modules();
        withFailedPom.set(2, module("demo:other:1", "other", "jar", List.of("demo:gen:1"), ModuleBuild.Result.SUCCEEDED, StringUtils.EMPTY));
        withFailedPom.add(module("demo:gen:1", "gen", "pom", List.of(), ModuleBuild.Result.FAILED, failed));
        CompileFailure failure = checked(withFailedPom, commit);

        assertEquals(2, failure.getErrors().size());
        assertFalse(failure.isChangesCompiled(), "a failed pom module");

        List<ReactorBuild.Module> withUncheckedPom = modules();
        withUncheckedPom.set(2, module("demo:other:1", "other", "jar", List.of("demo:gen:1"), ModuleBuild.Result.SUCCEEDED, StringUtils.EMPTY));
        withUncheckedPom.add(module("demo:gen:1", "gen", "pom", List.of(), ModuleBuild.Result.UNCHECKED, StringUtils.EMPTY));

        assertEquals(UNCOMPILED, checked(withUncheckedPom, commit), "a pom module whose compiler could not fail");
    }
    /** a path under a symbolic link loop has no real path, and could hold anything */
    @Test
    void anInputWithoutARealPathReadsTheWholeWorkTree() throws IOException, GitAPIException {
        write("other/src/main/java/demo/other/Other.java", "class Other { int x; }");
        RevCommit commit = commit();
        Path loop = Files.createDirectories(workTree.resolve("twin/loop"));
        Files.createSymbolicLink(loop.resolve("a"), Paths.get("b"));
        Files.createSymbolicLink(loop.resolve("b"), Paths.get("a"));
        List<ReactorBuild.Module> modules = modules();
        modules.add(new ReactorBuild.Module("demo:twin:1", workTree.resolve("twin").toString(), workTree.resolve("twin/pom.xml").toString(), "jar",
                List.of(loop.resolve("a/src").toString()), List.of(), ModuleBuild.Result.NOT_BUILT, StringUtils.EMPTY));

        assertEquals(new CompileFailure(List.of(error(API, 5, 16, MISSING_SYMBOL)), false), checked(modules, commit));
    }
    /** a configured {@code /} is a web context path, not an input, and no changed file lies outside the work tree */
    @Test
    void aPathOutsideTheWorkTreeIsNoInput() throws IOException, GitAPIException {
        write("other/src/main/java/demo/other/Other.java", "class Other { int x; }");
        List<ReactorBuild.Module> modules = modules();
        modules.add(new ReactorBuild.Module("demo:site:1", workTree.resolve("twin").toString(), workTree.resolve("twin/pom.xml").toString(), "jar",
                List.of(workTree.getRoot().toString(), elsewhere.toString()), List.of(), ModuleBuild.Result.NOT_BUILT, StringUtils.EMPTY));

        assertEquals(new CompileFailure(List.of(error(API, 5, 16, MISSING_SYMBOL)), true), checked(modules, commit()));
    }
    @Test
    void aModuleWhoseCompilerCouldNotFailDidNotCompileWhatItSees() throws IOException, GitAPIException {
        write("other/src/main/java/demo/other/Other.java", "class Other { int x; }");
        List<ReactorBuild.Module> modules = modules();
        modules.set(2, module("demo:other:1", "other", "jar", List.of(), ModuleBuild.Result.UNCHECKED, StringUtils.EMPTY));

        assertEquals(UNCOMPILED, checked(modules, commit()), "failOnError=false succeeds whatever the code");
    }
    @Test
    void aModuleThatFailedOnAnythingButCompileErrorsSendsNone() throws IOException, GitAPIException {
        write("other/src/main/java/demo/other/Other.java", "class Other { int x; }");
        List<ReactorBuild.Module> modules = modules();
        modules.set(2, module("demo:other:1", "other", "jar", List.of(), ModuleBuild.Result.FAILED, StringUtils.EMPTY));

        assertEquals(CompileFailure.none(), checked(modules, commit()));
    }
    private CompileFailure checked(List<ReactorBuild.Module> modules, RevCommit commit) throws IOException {
        return CompilerErrors.checked(modules, git.getRepository(), commit.getName());
    }
    private List<ReactorBuild.Module> modules() {
        String failed = workTree.resolve(API) + ":[5,16] cannot find symbol\n  symbol:   variable identity\n  location: class demo.api.Api\n";
        List<String> everyModule = List.of("demo:core:1", "demo:other:1", "demo:api:1", "demo:web:1", "demo:bom:1");
        return Lists.newArrayList(
                module("demo:root:1", ".", "pom", everyModule, ModuleBuild.Result.SUCCEEDED, StringUtils.EMPTY),
                module("demo:core:1", "core", "jar", List.of("demo:api:1", "demo:web:1"), ModuleBuild.Result.SUCCEEDED, StringUtils.EMPTY),
                module("demo:other:1", "other", "jar", List.of(), ModuleBuild.Result.SUCCEEDED, StringUtils.EMPTY),
                module("demo:api:1", "api", "jar", List.of("demo:web:1"), ModuleBuild.Result.FAILED, failed),
                module("demo:web:1", "web", "jar", List.of(), ModuleBuild.Result.NOT_BUILT, StringUtils.EMPTY),
                module("demo:bom:1", "bom", "pom", List.of(), ModuleBuild.Result.SUCCEEDED, StringUtils.EMPTY));
    }
    private ReactorBuild.Module module(String id, String directory, String packaging, List<String> downstream, ModuleBuild.Result result,
            String messages) {
        Path basedir = workTree.resolve(directory).normalize();
        List<String> inputs = List.of(basedir.resolve("src/main/java").toString(), basedir.resolve("src/test/java").toString());
        return new ReactorBuild.Module(id, basedir.toString(), basedir.resolve("pom.xml").toString(), packaging, inputs, downstream, result, messages);
    }
    private RevCommit commit() throws GitAPIException {
        git.add().addFilepattern(".").call();
        return git.commit().setMessage("change").setAuthor("dev", "dev@example.test").setCommitter("dev", "dev@example.test").setSign(false).call();
    }
    private void write(String path, String content) throws IOException {
        Path file = workTree.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
    private static CompileErrorModel error(String path, int line, int column, String message) {
        return new CompileErrorModel().path(path).line(line).column(column).message(message);
    }
}
