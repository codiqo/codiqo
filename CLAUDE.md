# CLAUDE.md

Behavioral guidelines to reduce common LLM coding mistakes. Merge with project-specific instructions as needed.

**Tradeoff:** These guidelines bias toward caution over speed. For trivial tasks, use judgment.

## 1. Think Before Coding

**Don't assume. Don't hide confusion. Surface tradeoffs.**

Before implementing:
- State your assumptions explicitly. If uncertain, ask.
- If multiple interpretations exist, present them - don't pick silently.
- If a simpler approach exists, say so. Push back when warranted.
- If something is unclear, stop. Name what's confusing. Ask.

## 2. Simplicity First

**Minimum code that solves the problem. Nothing speculative.**

- No features beyond what was asked.
- No abstractions for single-use code.
- No "flexibility" or "configurability" that wasn't requested.
- No error handling for impossible scenarios.
- If you write 200 lines and it could be 50, rewrite it.

Ask yourself: "Would a senior engineer say this is overcomplicated?" If yes, simplify.

## 3. Surgical Changes

**Touch only what you must. Clean up only your own mess.**

When editing existing code:
- Don't "improve" adjacent code, comments, or formatting.
- Don't refactor things that aren't broken.
- Match existing style, even if you'd do it differently.
- If you notice unrelated dead code, mention it - don't delete it.

When your changes create orphans:
- Remove imports/variables/functions that YOUR changes made unused.
- Don't remove pre-existing dead code unless asked.

The test: Every changed line should trace directly to the user's request.

## 4. Goal-Driven Execution

**Define success criteria. Loop until verified.**

Transform tasks into verifiable goals:
- "Add validation" → "Write tests for invalid inputs, then make them pass"
- "Fix the bug" → "Write a test that reproduces it, then make it pass"
- "Refactor X" → "Ensure tests pass before and after"

Strong success criteria let you loop independently. Weak criteria ("make it work") require constant clarification.

---

**These guidelines are working if:** fewer unnecessary changes in diffs, fewer rewrites due to overcomplication, and clarifying questions come before implementation rather than after mistakes.

# Codiqo Development Guidelines

## Multi-Language by Design

**Codiqo analyzes Java today, but is designed as a multi-language tool.** Kotlin, Scala, and JavaScript/TypeScript are expected next, and most analysis logic should generalize. Engineer with that constraint in mind:

- **Name by capability, not by language.** Prefer `requiresLineFiltering`, `isStructuredLanguage`, `hasJvmTypes` over `isJava` whenever the underlying logic isn't Java-exclusive. A predicate that happens to return true only for Java today, but conceptually applies to Kotlin/Scala tomorrow, must not be named after Java.
- **Avoid hard-coded language branches in shared code.** Don't sprinkle `if (isJava)` through general modules — push the language-specific behavior behind a capability check (`LanguageCapabilities.requiresLineFiltering(file)`) or into the language-specific module.
- **Keep language-specific code in language-specific modules.** Java-only logic belongs in `lang-java/` (e.g., bytecode parsing, JDT integration, PMD rules). Shared modules (`api/`, `llm/`, `maven-plugin/`) should treat language as data, not as a hardcoded assumption. The one exception is a language's row in `FileKinds` (`lang-config`): the rules that read a file's lines (its wire value, extensions, comment and import filter, whether its whitespace is free-form, so a re-indent or a spacing-only change is cosmetic, its call shape, how it is scored), which the server scores with and reads without the language modules.
- **Question every Java reference.** When you write `Java`, `java`, or `.java` in a name, type, or string in shared code, stop and ask: "Would this same logic apply to Kotlin or JavaScript?" If yes, rename or abstract before committing.
- **Bad:** `boolean isJava = isJavaFile(file);` used to gate line-filtering.
- **Good:** `boolean requiresLineFiltering = LanguageCapabilities.requiresLineFiltering(file);` — the predicate names the capability, and the per-language answer lives in one place: the file kind's row in `FileKinds`, which `LanguageCapabilities` reads (a `@UtilityClass`, since `LanguageEnum` is generated from OpenAPI and can't host instance methods).

## Build Facts Come From the Build Tool

**Never infer a build fact from the directory layout.** Where a module's classes, coverage data or test reports live is
a build-tool decision, and every one of those locations is configurable. Ask Maven or Gradle for it and propagate the
answer through `ProjectSpec`/`JvmProjectSpec` — the way `coverage()` and `getTestReportDirectories()` already do. The
analysis side must never rebuild one path from another.

- **Maven:** read the effective POM — `MavenProject.getPlugin(...)`, then the plugin-level and per-execution `Xpp3Dom`
  configuration, falling back to the plugin's documented default. `SurefirePlugins` and `TestReportDirectories` are the
  pattern to copy. Remember that a plugin parameter with no `<expression>` in its descriptor (surefire's
  `reportsDirectory`, for one) cannot be overridden with `-D`, so the configured value is the only source of truth.
- **Gradle:** read the task or extension that owns the answer — `test.getReports().getJunitXml().getOutputLocation()`,
  `sourceSet.getJava().getClassesDirectory()` — in `GradleModelCollector`, and carry it across the process boundary in
  `ModuleData`; how each project built, which a failed build's compile errors are read from, is read in `ModuleBuilds`
  and carried in `ModuleBuildData`.
- If codiqo depends on a build setting being enabled, pin it where codiqo already owns the task (`ownJacoco`,
  `ownTestExecution`) instead of hoping the project left it alone.

```java
// Bad - walks up from target/classes and straight off the end of the repository
File buildDir = outputDir.getParentFile();
File gradleBuild = buildDir.getParentFile().getParentFile();   // for Maven this is ABOVE the module
if (containsJunitReports(new File(gradleBuild, "test-results"))) { ... }

// Good - the build tool said where the reports are, so only look there
return jvm.getTestReportDirectories().stream().anyMatch(JavaLanguageSpec::containsJunitReports);
```

**A corner-case patch is not a fix.** When a guard exists to paper over a wrong model — a path-suffix comparison
standing in for a real relativization, a fallback that derives a file name from a class name — correct the model and
delete the guard. Prefer the fundamental change even when it touches more files than the workaround would.

## Code Organization

### Method Ordering in Classes
1. **Non-static methods first**, then static methods
2. Within each group, order by importance: **complex/high-level → utility/helper**
3. Public API methods come before private implementation details

```java
public class Example {
    private static final int THRESHOLD = 10;
    private final Config config;
    public Example(Config config) { ... }
    public Result process(Input input) { ... }
    private void doComplexWork() { ... }
    private void doSimpleWork() { ... }
    private static Result compute(Data data) { ... }
    private static boolean isValid(String s) { ... }
    private static class Helper { ... }
}
```

### Static Methods
**If a method can be declared static, it should be**. Methods that don't access instance state should be static:

```java
// Good - method doesn't use instance fields, so it's static
private static String formatScore(double value) {
    return String.format("%.2f", value);
}

// Bad - method could be static but isn't
private String formatScore(double value) {
    return String.format("%.2f", value);
}
```

### No Package-Private Members
**Main code never uses package-private scope.** A member or class is `private` or `public`. One that is public only so
a test can reach it carries Guava's `@VisibleForTesting`. Tests keep JUnit's
package-private convention, and `@Value` fields are already private.

```java
// Good
@VisibleForTesting
public static int countSourceLines(Collection<File> files) { ... }
private static String readable(String descriptor) { ... }

// Bad - package-private scope in main code
static int countSourceLines(Collection<File> files) { ... }
String readable(String descriptor) { ... }
```

### Class Body Spacing
**No blank line after class declaration**. The first member should immediately follow the opening brace.

**One blank line before the first method/constructor** to separate fields from behavior:

```java
// Good
public class Example {
    private static final int THRESHOLD = 10;
    private final Config config;

    public Example(Config config) { ... }
    public void process() { ... }
}

// Bad - blank line after class declaration
public class Example {

    private static final int THRESHOLD = 10;
}

// Bad - no blank line before first method
public class Example {
    private final Config config;
    public Example(Config config) { ... }
}
```

### Field Spacing
**Blank line between fields when at least one has an annotation**. When fields carry annotations (e.g. `@Inject`, `@Parameter`, `@Nullable`), separate them with blank lines for readability. Plain fields without annotations stay together.

**Blank line between static and non-static field groups**:

```java
// Good - static constants together, blank line before non-static, annotated fields separated
public static final String JAR_EXTENSION = "jar";
public static final String LOMBOK_GROUP_ID = "org.projectlombok";

@Inject
private RuntimeInformation runtimeInformation;

@Inject
protected RepositorySystem repositorySystem;

@Parameter(property = "codiqo.javaHome")
protected File javaHome;

@Parameter(property = "codiqo.mavenHome")
protected File mavenHome;

// Good - plain non-static fields without annotations stay together
private final Config config;
private final String name;

// Bad - no separation between static and non-static
public static final String JAR_EXTENSION = "jar";
@Inject
private RuntimeInformation runtimeInformation;
@Inject
protected RepositorySystem repositorySystem;

// Bad - annotated fields crammed together
@Inject
private RuntimeInformation runtimeInformation;
@Inject
protected RepositorySystem repositorySystem;
@Parameter(property = "codiqo.javaHome")
protected File javaHome;
```

### Method Spacing
**No blank lines between methods**. Methods should follow each other directly:

```java
// Good
public void methodOne() {
    // implementation
}
private void methodTwo() {
    // implementation
}
private void methodThree() {
    // implementation
}

// Bad - unnecessary blank lines
public void methodOne() {
    // implementation
}

private void methodTwo() {
    // implementation
}

private void methodThree() {
    // implementation
}
```

### Method/Constructor Body Grouping
**Use blank lines inside method and constructor bodies to separate logical groups of statements.** Each group typically creates/configures a distinct object or performs a distinct conceptual step. This creates visual "paragraphs" that make the flow readable:

```java
// Good - blank lines separate logical groups
public HtmlReportBuilder(RunArgs args) {
    this.args = Objects.requireNonNull(args);

    ClassLoaderTemplateResolver htmlResolver = new ClassLoaderTemplateResolver();
    htmlResolver.setPrefix("thymeleaf/html/");
    htmlResolver.setSuffix(".html");
    htmlResolver.setTemplateMode(TemplateMode.HTML);
    htmlResolver.setCharacterEncoding(StandardCharsets.UTF_8.name());
    htmlResolver.setCacheable(true);

    templateEngine = new TemplateEngine();
    templateEngine.setTemplateResolver(htmlResolver);

    ClassLoaderTemplateResolver textResolver = new ClassLoaderTemplateResolver();
    textResolver.setPrefix("thymeleaf/templates/");
    textResolver.setSuffix(".txt");
    textResolver.setTemplateMode(TemplateMode.TEXT);
    textResolver.setCharacterEncoding(StandardCharsets.UTF_8.name());
    textResolver.setCacheable(true);

    textTemplateEngine = new TemplateEngine();
    textTemplateEngine.setTemplateResolver(textResolver);
}

// Bad - wall of code without visual separation
public HtmlReportBuilder(RunArgs args) {
    this.args = Objects.requireNonNull(args);
    ClassLoaderTemplateResolver htmlResolver = new ClassLoaderTemplateResolver();
    htmlResolver.setPrefix("thymeleaf/html/");
    htmlResolver.setSuffix(".html");
    htmlResolver.setTemplateMode(TemplateMode.HTML);
    htmlResolver.setCharacterEncoding(StandardCharsets.UTF_8.name());
    htmlResolver.setCacheable(true);
    templateEngine = new TemplateEngine();
    templateEngine.setTemplateResolver(htmlResolver);
    ClassLoaderTemplateResolver textResolver = new ClassLoaderTemplateResolver();
    textResolver.setPrefix("thymeleaf/templates/");
    textResolver.setSuffix(".txt");
    textResolver.setTemplateMode(TemplateMode.TEXT);
    textResolver.setCharacterEncoding(StandardCharsets.UTF_8.name());
    textResolver.setCacheable(true);
    textTemplateEngine = new TemplateEngine();
    textTemplateEngine.setTemplateResolver(textResolver);
}
```

Group boundaries typically occur:
- After field assignments / `this.x = ...` blocks
- Between creation + configuration of different objects
- Before a return statement when preceded by computation
- Between setup, execution, and result-processing phases
- Between delegate method calls grouped by parameter affinity
- Between each "default + conditional override" block

**Delegate calls grouped by parameter affinity** — when calling multiple helper methods, group them by what they operate on and separate groups with blank lines:

```java
// Good - response-only populators together, request-dependent ones separate
populateEffortBreakdown(ctx, response, result.getPreComputedScores());
populateQualityMultiplier(ctx, response);
populateArchitectureBonus(ctx, response);
populateRiskAssessment(ctx, response);
populateStaticAnalysisReview(ctx, response);

populateBlastRadius(ctx, response, request);
populateCpdDetails(ctx, request);

// Bad - all mixed together without grouping
populateEffortBreakdown(ctx, response, result.getPreComputedScores());
populateQualityMultiplier(ctx, response);
populateBlastRadius(ctx, response, request);
populateArchitectureBonus(ctx, response);
populateCpdDetails(ctx, request);
populateRiskAssessment(ctx, response);
populateStaticAnalysisReview(ctx, response);
```

**Each "default + conditional override" block is its own paragraph** — when a variable has a default value and a conditional override, that entire unit (declaration + if + setVariable) forms one paragraph:

```java
// Good - blank line between each self-contained block
Tags tags = response.getTags();

List<String> techTags = Collections.emptyList();
if (Objects.nonNull(tags) && Objects.nonNull(tags.getTechnical())) {
    techTags = tags.getTechnical();
}
ctx.setVariable("technicalTags", techTags);

List<String> funcTags = Collections.emptyList();
if (Objects.nonNull(tags) && Objects.nonNull(tags.getFunctional())) {
    funcTags = tags.getFunctional();
}
ctx.setVariable("functionalTags", funcTags);

// Bad - no separation between blocks
Tags tags = response.getTags();
List<String> techTags = Collections.emptyList();
if (Objects.nonNull(tags) && Objects.nonNull(tags.getTechnical())) {
    techTags = tags.getTechnical();
}
ctx.setVariable("technicalTags", techTags);
List<String> funcTags = Collections.emptyList();
if (Objects.nonNull(tags) && Objects.nonNull(tags.getFunctional())) {
    funcTags = tags.getFunctional();
}
ctx.setVariable("functionalTags", funcTags);
```

**Batch of simple direct assignments stays together** — consecutive single-line assignments without logic don't need blank lines between them:

```java
// Good - direct assignments form one continuous block
ctx.setVariable("commitId", reportContext.getCommitId());
ctx.setVariable("author", reportContext.getAuthor());
ctx.setVariable("authorEmail", reportContext.getAuthorEmail());
ctx.setVariable("timestamp", reportContext.getTimestamp());
ctx.setVariable("message", reportContext.getCommitMessage());
```

### Inline Single-Use Variables
**Don't create intermediate variables that are only used once as a direct argument.** Inline the expression:

```java
// Good - inline single-use value
ctx.setVariable("findings", buildFindings(response));
ctx.setVariable("recommendations", Optional.ofNullable(response.getReasons()).orElse(Collections.emptyList()));
ctx.setVariable("totalFilesChanged", request.getFileChanges().size());

// Bad - unnecessary intermediate variables
List<FindingView> findings = buildFindings(response);
ctx.setVariable("findings", findings);
List<String> recommendations = Optional.ofNullable(response.getReasons()).orElse(Collections.emptyList());
ctx.setVariable("recommendations", recommendations);
int totalFiles = request.getFileChanges().size();
ctx.setVariable("totalFilesChanged", totalFiles);
```

Exception: Keep the variable when used more than once, when the expression is very long and naming aids readability, or when debugging requires inspecting the value.

## Magic Numbers

**Extract magic numbers into named constants** to improve readability:

```java
// Good
private static final double TEST_CODE_PENALTY_WEIGHT = 0.2;
private static final double OVERLAP_THRESHOLD = 0.4;

effectivePenalty += clone.isAllTestCode() ? TEST_CODE_PENALTY_WEIGHT : 1.0;
boolean introduced = overlapRatio > OVERLAP_THRESHOLD;

// Bad - magic numbers inline
effectivePenalty += clone.isAllTestCode() ? 0.2 : 1.0;
boolean introduced = overlapRatio > 0.4;
```

Exception: Common values like `0`, `1`, `-1`, `100` in obvious contexts (loop bounds, percentages) don't need constants.

## Null Checks

Use `Objects.isNull()` and `Objects.nonNull()` for null checks:

```java
// Good
if (Objects.isNull(value)) { ... }
if (Objects.nonNull(value)) { ... }

// Avoid
if (value == null) { ... }
if (value != null) { ... }
```

For simple null fallback values, use `Optional.ofNullable`:

```java
// Good
String name = Optional.ofNullable(user.getName()).orElse("Unknown");
Integer count = Optional.ofNullable(getCount()).orElse(0);

// Avoid
String name = user.getName() != null ? user.getName() : "Unknown";
Integer count = getCount() != null ? getCount() : 0;
```

## Complex Null-Check Ternaries

**For multi-level null checks with fallback defaults, use default assignment + if statement** instead of complex ternary expressions:

```java
// Good - default + if for multi-level null checks
Tags responseTags = response.getTags();
List<String> tags = Collections.emptyList();
if (Objects.nonNull(responseTags) && Objects.nonNull(responseTags.getItems())) {
    tags = responseTags.getItems();
}

// Good - Optional.ofNullable for simple single-level null fallback (see Null Checks above)
ctx.setVariable("items", Optional.ofNullable(data.getItems()).orElse(Collections.emptyList()));

// Bad - complex ternary with chained null checks
List<String> tags = Objects.nonNull(response.getTags()) && Objects.nonNull(response.getTags().getItems())
        ? response.getTags().getItems()
        : Collections.emptyList();
```

### Never Re-Walk a Getter Chain Inside a Condition

**A compound condition must not evaluate the same getter chain twice.** Operand *count* is not the problem —
`BooleanUtils.and(new boolean[] { enabled, Objects.nonNull(request) })` is fine. The problem is re-deriving the same value, which makes the
condition long, hides what is actually being tested, and forces the reader to diff two near-identical chains.

Bind the intermediate once. Where the outer hop is a null check, nesting is what makes the binding possible:

```java
// Bad - the chain is walked 5 times across 6 lines
if (Objects.nonNull(response.getEffortBreakdown())
        && Objects.nonNull(response.getEffortBreakdown().getDiffClassification())
        && CollectionUtils.isNotEmpty(response.getEffortBreakdown().getDiffClassification().getMovedPairs())) {
    log.warn("count=%d", response.getEffortBreakdown().getDiffClassification().getMovedPairs().size());
    response.getEffortBreakdown().getDiffClassification().setMovedPairs(new ArrayList<>());
}

// Good - nest the outer null check so the intermediate can be named
if (Objects.nonNull(submission.getProject())) {
    for (ModuleModel module : CollectionUtils.emptyIfNull(submission.getProject().getModules())) {
        ModuleQualityModel quality = module.getQuality();
        if (Objects.nonNull(quality) && CollectionUtils.isNotEmpty(quality.getCriticalViolations())) { ... }
    }
}
```

When three or more call sites need the same two-hop walk, give it one accessor returning `Optional` rather than
repeating the guard:

```java
private static Optional<DiffClassification> diffClassification(LlmScoringResponse response) {
    return Optional.ofNullable(response.getEffortBreakdown()).map(EffortBreakdown::getDiffClassification);
}

// call sites then read as
diffClassification(response).filter(c -> CollectionUtils.isNotEmpty(c.getMovedPairs())).ifPresent(c -> { ... });
if (diffClassification(response).isEmpty()) { return PerFileResult.empty(); }
```

This does **not** apply to a condition that tests the same cheap accessor with two different predicates
(`block.getLocation().getStartLine() <= start && end <= block.getLocation().getEndLine()`) — that is one range
test, and splitting it obscures the range. Leave those alone.

For nested ternaries, use if/else if:

```java
// Good - if/else if
RiskLevel risk;
if (callers > HIGH_THRESHOLD) {
    risk = RiskLevel.HIGH;
} else if (callers > MODERATE_THRESHOLD) {
    risk = RiskLevel.MODERATE;
} else {
    risk = RiskLevel.LOW;
}

// Bad - nested ternary
RiskLevel risk = callers > HIGH_THRESHOLD ? RiskLevel.HIGH :
        callers > MODERATE_THRESHOLD ? RiskLevel.MODERATE : RiskLevel.LOW;
```

When multiple fields share the same parent null check, restructure with an outer if block or early return:

```java
// Good - outer null check eliminates repeated && chains
if (Objects.isNull(review)) {
    ctx.setVariable("items", Collections.emptyList());
    ctx.setVariable("count", 0);
    return;
}
ctx.setVariable("items", Optional.ofNullable(review.getItems()).orElse(Collections.emptyList()));
ctx.setVariable("count", CollectionUtils.size(review.getItems()));

// Bad - repeated && chains
ctx.setVariable("items", Objects.nonNull(review) && Objects.nonNull(review.getItems()) ? review.getItems() : Collections.emptyList());
ctx.setVariable("count", Objects.nonNull(review) && Objects.nonNull(review.getItems()) ? review.getItems().size() : 0);
```

## Fail Fast - No Defensive Programming

**Do not add null/empty checks at the start of methods that silently return.** The caller is responsible for passing valid data. If invalid data is passed, let it fail fast (NPE) so bugs are discovered immediately.

**Patterns to avoid:**

```java
// Bad - defensive null check on method argument
private Result mapSomething(Input input) {
    if (Objects.isNull(input)) {
        return null;  // silent failure hides bugs
    }
    // ... actual logic
}

// Bad - defensive null check that returns early
public void mapToResult(Response response, Result result) {
    if (Objects.isNull(response) || Objects.isNull(result)) {
        return;  // the caller ensures valid arguments
    }
    // ... actual logic
}

// Bad - defensive empty check
private void processItems(List<Item> items) {
    if (CollectionUtils.isEmpty(items)) {
        return;  // the caller decides whether to call
    }
    // ... actual logic
}
```

**Correct approach - trust the caller, fail fast:**

```java
// CORRECT - just do the work, NPE if contract violated
private Result mapSomething(Input input) {
    return Result.builder()
            .value(input.getValue())  // NPE if input is null - that's correct!
            .build();
}

// CORRECT - caller ensures valid arguments
public void mapToResult(Response response, Result result) {
    result.setScore(response.getScore());  // NPE if null - caller's fault
}

// CORRECT - works with empty list (no items processed), NPE on null
private void processItems(List<Item> items) {
    for (Item item : items) {
        process(item);
    }
}
```

**The only exceptions:**
1. System boundaries (user input, external APIs, public library interfaces)
2. Checking optional **data fields** (not method arguments) from external sources like LLM responses where fields may legitimately be absent

**Mapper methods — null checks belong at call sites, not inside mappers:**

```java
// CORRECT - check the data field at the call site before invoking mapper
if (Objects.nonNull(llmResponse.getRiskAssessment())) {
    result.setRiskAssessment(mapRiskAssessment(llmResponse.getRiskAssessment()));
}

// CORRECT - for enum fields with a default, use Optional at call site
result.setRiskLevel(Optional.ofNullable(riskAssessment.getRiskLevel())
        .map(Mapper::mapRiskLevel).orElse(RiskLevelEnum.LOW));

// CORRECT - for list fields, use Optional at call site
toReturn.setItems(Optional.ofNullable(source.getItems())
        .map(Mapper::mapItems).orElse(Collections.emptyList()));

// Bad - null/empty guard inside the mapper method itself
private static RiskAssessmentModel mapRiskAssessment(RiskAssessment riskAssessment) {
    if (Objects.isNull(riskAssessment)) { return null; }  // belongs at the call site
    // ...
}
private static List<Item> mapItems(List<SourceItem> items) {
    if (CollectionUtils.isEmpty(items)) { return Collections.emptyList(); }
    // ...
}
```

## Return Variable Naming

Use `toReturn` for method return variables:

```java
// Good
public Result buildResult() {
    Result toReturn = new Result();
    toReturn.setValue(compute());
    return toReturn;
}

// Also acceptable for simple cases
public int calculate() {
    return a + b;
}
```

## Utility Libraries - Guava, Apache Commons & Lombok

Guava, Apache Commons and Lombok are available to the modules that declare them. **Prefer these utilities over manual implementations**.

Before hand-rolling anything — a file filter, a path join, a separator character, a null-safe default, a value class —
check whether Guava, commons-lang3, commons-io, commons-collections4, commons-math3, ASM or Lombok already ships it.
They usually do, and the shipped version already handles the edge case the hand-rolled one is about to get wrong.

**Guava is used freely, as in codiqo-backend**: `Lists`/`Maps`/`Sets`, `Splitter`/`Joiner`, `Multiset`/`Multimap`/
`BiMap`, `ListenableFuture`/`Futures`/`MoreExecutors`, `ThreadFactoryBuilder`, `Suppliers.memoize`, `Hashing`,
`BaseEncoding`, `CaseFormat` and `@VisibleForTesting`. Each module that uses it declares `guava` itself (the
dependency analyzer fails the build otherwise).

### Math - Use Apache Commons Math

```java
// Good
import org.apache.commons.math3.util.Precision;
double rounded = Precision.round(value, 2);

// Avoid
double rounded = Math.round(value * 100.0) / 100.0;
```

### Collections - Use Guava

Prefer Guava factory methods over `new` constructors; immutable literals stay on the JDK factories (`List.of`,
`Set.of`, `Map.of`):

```java
// Good
List<String> items = Lists.newArrayList();
List<String> copy = Lists.newArrayList(source);
Set<String> unique = Sets.newHashSet();
Map<String, Integer> counts = Maps.newHashMap();
Map<String, Item> ordered = Maps.newLinkedHashMap();
Set<String> fixed = Set.of("a", "b");

// Avoid
List<String> items = new ArrayList<>();
Set<String> unique = new HashSet<>();
Map<String, Integer> counts = new HashMap<>();
```

For the shapes the JDK does not provide, use Guava's:

```java
// Good
BiMap<String, String> bidi = HashBiMap.create();                       // .inverse() for the reverse lookup
SetMultimap<String, Item> byKey = MultimapBuilder.hashKeys().hashSetValues().build();
Multiset<String> counts = HashMultiset.create();                       // .count(x), .setCount(x, n), .elementSet()
```

commons-collections4 stays for its null-safe helpers (`CollectionUtils.isEmpty`, `emptyIfNull`, `MapUtils`), not
for collection types.

### Lombok @UtilityClass for Static-Only Classes

**Any class whose members are all static must be annotated with Lombok `@UtilityClass`.** The annotation marks the class final, hides the implicit default constructor, and makes every method/field static automatically — so you don't have to repeat `static` on each member or hand-write a private constructor.

```java
// Good - @UtilityClass handles final + private constructor + static promotion
import lombok.experimental.UtilityClass;

@UtilityClass
public class GitRefs {
    private static final Pattern HEAD_PATTERN = Pattern.compile(...);

    public String stripPrefix(String refName) { ... }
    public List<String> parentShas(RevCommit commit) { ... }
}

// Bad - hand-rolled utility class (noisy, easy to forget the private constructor)
public final class GitRefs {
    private GitRefs() {
    }

    public static String stripPrefix(String refName) { ... }
    public static List<String> parentShas(RevCommit commit) { ... }
}
```

Apply this to every existing and new utility class. Examples already in the codebase: [JGit](api/src/main/java/io/codiqo/util/JGit.java), [DriverScore](api/src/main/java/io/codiqo/api/metrics/DriverScore.java), [Env](api/src/main/java/io/codiqo/util/Env.java).

### Lombok @Builder with Collections

**When using Lombok `@Builder`, all collection fields (List, Set, Map) must have `@Builder.Default` with Guava factory initialization**:

```java
// Good - @Builder.Default with Guava factory
@Data
@Builder
public class Response {
    @Builder.Default
    private List<String> items = Lists.newArrayList();
    @Builder.Default
    private Set<Integer> ids = Sets.newHashSet();
    @Builder.Default
    private Map<String, Object> metadata = Maps.newHashMap();
}

// Bad - no @Builder.Default (builder creates null collections)
@Data
@Builder
public class Response {
    private List<String> items;  // Will be null when built!
    private Set<Integer> ids;
    private Map<String, Object> metadata;
}
```

This ensures:
- Collections are never null when using the builder
- Safe iteration without null checks

### Two- or Three-Field Values Extend commons-lang3 Tuples

**A value class with exactly two or three fields extends `ImmutablePair` / `ImmutableTriple`** (or `MutablePair` /
`MutableTriple` for a mutable holder) instead of carrying Lombok `@Value`/`@Data`. It keeps readable, named getters
that delegate to the tuple, so callers never see `getLeft()`:

```java
// Good
public static final class FileChurn extends ImmutableTriple<Integer, Integer, Integer> {
    public FileChurn(int commits, int recentCommits, int recentFixCommits) {
        super(commits, recentCommits, recentFixCommits);
    }
    public int getCommits() {
        return getLeft();
    }
    public int getRecentCommits() {
        return getMiddle();
    }
    public int getRecentFixCommits() {
        return getRight();
    }
}
```

- **Never for a class that takes part in JSON** — a Jackson/Gson DTO, an LLM request/response schema class, anything a
  mapper reads or writes or that sits inside such a class. A tuple implements `Map.Entry`, which Jackson writes as
  `{key: value}`, silently changing the document. Those stay `@Value`/`@Data`.
- Make the class `final`, as `@Value` did. Four or more fields stay `@Value`.
- A field named `key` or `value` collides with `Map.Entry.getKey()/getValue()`: drop the named getter and use the
  inherited one, which returns the boxed component — and compare boxed values with `.doubleValue()`/`.equals`,
  never `==`.
- `toString()` prints `(a,b,c)` and `hashCode()` differs from Lombok's: do not rely on either for output.

**A composite map or set key is a value, never a joined string.** `file + ":" + line` and `path + "#" + signature`
collide when a part contains the separator and hide what the key is made of: use `Pair.of(file, line)` /
`Triple.of(...)`, or a `@Value` class for four or more parts (`StaticFindings.FindingKey`). A member's identity is a
path of typed steps (`JavaSourceIdentity.Step`), and a Java signature written by two different producers is compared
through `JavaSignatures.comparable`, never by regexes that re-derive one side's naming. Wire formats a model or a
user reads (a moved pair's `file:line->file:line`, Maven `groupId:artifactId`) stay strings.

### Lombok @Value Instead of Java Records

**Do not declare Java `record`s.** Immutable value objects use Lombok `@Value`; mutable holders use `@Data`. Every data
class in the codebase is then generated the same way.

```java
// Good
@Value
private static class CoverageTotals {
    int classes;
    int packages;
    int lines;
    int coveredLines;
}

// Bad
private record CoverageTotals(int classes, int packages, int lines, int coveredLines) {}
```

`@Value` supplies final fields, getters, `equals`/`hashCode`/`toString` and an all-args constructor, so it is a direct
replacement — but the accessors are named differently and three details bite:

- **Accessors become `getXxx()`, and a `boolean` field becomes `isXxx()`** — `timedOut` reads as `isTimedOut()`, never
  `getTimedOut()`. Method *references* break as well (`FileRow::path` becomes `FileRow::getPath`), and javac reports
  those as "invalid method reference" rather than "cannot find symbol", so grepping for `.method()` misses them.
- **A hand-written constructor suppresses the generated one.** `@Value` omits its all-args constructor as soon as any
  constructor exists, so a class that keeps a convenience constructor must add `@AllArgsConstructor` explicitly.
- **In a `sealed` hierarchy, write `final` yourself.** A permitted subclass has to be `final`, `sealed` or `non-sealed`
  when javac checks the permits clause; do not depend on Lombok adding `final` during annotation processing.

Nested classes need an explicit `static` (records were implicitly static). A hand-written `toString()` is fine — Lombok
skips generating any method that already exists.

The one exception is Java source embedded in a test fixture *as a string* (the PMD type-inference crash reproduction,
for example): that is input data, not project code.

### Strings - Use Apache Commons & Guava

**Use Apache Commons for null-safe checks and defaults:**

```java
// Good
if (StringUtils.isBlank(input)) { ... }
String result = StringUtils.defaultIfEmpty(value, "default");

// Avoid
if (input == null || input.trim().isEmpty()) { ... }
```

**Use Guava `Splitter` for splitting strings** — always use `trimResults()` and `omitEmptyStrings()`, unless an
empty or untrimmed part means something (a diff line, a CSV cell), where `String.split` / `splitPreserveAllTokens`
stay. `Splitter` does not accept `null`: give it `StringUtils.defaultString(input)` when the input may be absent.

```java
// Good - Guava Splitter with trimResults and omitEmptyStrings
List<String> items = Splitter.on(',').trimResults().omitEmptyStrings().splitToList(input);
List<String> lines = Splitter.on(CharUtils.LF).trimResults().omitEmptyStrings().splitToList(text);
List<String> words = Splitter.on(CharMatcher.whitespace()).omitEmptyStrings().splitToList(input);

// Avoid - manual split + trim
String[] items = input.split(",");
Arrays.stream(items).map(String::trim).filter(s -> !s.isEmpty())...
```

**Use Guava `Joiner` for joining strings** — use `skipNulls()` when nulls are possible. A stream that maps its
elements first keeps `Collectors.joining`:

```java
// Good - Guava Joiner
String joined = Joiner.on(", ").join(items);
String joined = Joiner.on(", ").skipNulls().join(items);
String joined = items.stream().map(Item::getName).collect(Collectors.joining(", "));

// Avoid
String joined = StringUtils.join(items, ", ");
String joined = String.join(", ", items);
```

### Concurrency - Use Guava

Name and configure threads with `ThreadFactoryBuilder`, wrap an executor with Guava's forwarding classes rather than
a hand-written delegate, shut a pool down with `MoreExecutors.shutdownAndAwaitTermination`, and memoize with
`Suppliers.memoize`. A retry's `Thread.sleep` stays interruptible: `Uninterruptibles` is only for code that would
otherwise swallow the interrupt and carry on.

```java
// Good
ThreadFactory threads = new ThreadFactoryBuilder().setNameFormat("codiqo-jdtls-%d").setDaemon(true).build();
Supplier<Tokenizer> tokenizer = Suppliers.memoize(() -> load(family));
MoreExecutors.shutdownAndAwaitTermination(executor, Duration.ofSeconds(10));

// Bad - a hand-rolled factory with its own counter
ThreadFactory threads = runnable -> new Thread(runnable, "codiqo-jdtls-" + counter.getAndIncrement());
```

### Character and String Constants

**Never write a bare `'\n'`, `"\n"` or `""`.** commons-lang3 publishes both the `char` and the `String` form of each,
and mixing literals with constants is how one separator ends up spelled three different ways in a single module.

| Literal | Constant |
| --- | --- |
| `'\n'` (char argument) | `CharUtils.LF` |
| `"\n"` (String argument) | `StringUtils.LF` |
| `'\r'` / `"\r"` | `CharUtils.CR` / `StringUtils.CR` |
| `""` | `StringUtils.EMPTY` |
| `" "` | `StringUtils.SPACE` |
| `"."` in front of an extension | `FilenameUtils.EXTENSION_SEPARATOR_STR` |

```java
// Good - pick the form the API actually takes
StringUtils.splitPreserveAllTokens(report, CharUtils.LF);        // takes a char
StringUtils.substringBefore(message, StringUtils.LF);            // takes a String
Joiner.on(StringUtils.LF).join(lines);
FileFilterUtils.suffixFileFilter(FilenameUtils.EXTENSION_SEPARATOR_STR + CLASS_EXTENSION);

// Bad - raw literals
StringUtils.splitPreserveAllTokens(report, '\n');
String.join("\n", lines);
log.info("");

// Bad - rebuilding a constant that already exists
private static final String LF = CharUtils.toString(CharUtils.LF);
```

`IOUtils.LINE_SEPARATOR` is deprecated: use `StringUtils.LF` for the unix form, and `System.lineSeparator()` only when
the platform's own separator is genuinely what is wanted.

Exception: a `\n` inside a larger literal is content, not a separator — leave `"line one\nline two"` alone.

### File Paths - Use Apache Commons IO

Use `FilenameUtils` for file path operations like getting extensions:

```java
// Good
import org.apache.commons.io.FilenameUtils;
String extension = FilenameUtils.getExtension(path);  // returns "java" for "File.java"
String baseName = FilenameUtils.getBaseName(path);    // returns "File" for "File.java"
String name = FilenameUtils.getName(path);            // returns "File.java" for "/path/to/File.java"

// Avoid
int dotIdx = path.lastIndexOf('.');
String extension = dotIdx > 0 ? path.substring(dotIdx + 1) : null;
```

For checking file types, prefer extension comparison over `endsWith`:

```java
// Good
if ("java".equals(FilenameUtils.getExtension(path))) { ... }

// Avoid
if (path.endsWith(".java")) { ... }
```

**Compose paths with the `Path` API, never with string concatenation.** A path is not a string. An empty component —
JaCoCo reports the default package as `""` — turns `packageName + '/' + fileName` into `/Foo.java`, which matches
nothing, while `Paths.get(packageName, fileName)` correctly yields `Foo.java`. Convert to the unix form with commons-io
where a comparison needs it, so both sides of that comparison are built by the same two primitives:

```java
// Good - the JDK composes, commons-io normalizes the separators
Path relative = Paths.get(packageName, fileName);
String key = FilenameUtils.separatorsToUnix(relative.toString());
String key = FilenameUtils.separatorsToUnix(sourceRoot.relativize(file).toString());   // the same key, other side

// Bad - hand-joined, and wrong for an empty component
String key = packageName + '/' + fileName;

// Bad - String.join has the identical empty-component bug; the problem is treating a path as a string
String key = String.join("/", packageName, fileName);

// Bad - FilenameUtils.concat emits SYSTEM separators and applies `..` normalization, neither of which a lookup key wants
String key = FilenameUtils.concat(packageName, fileName);
```

**Match paths by relativizing against a known root, not by comparing suffixes.**
`path.endsWith("com/example/Foo.java")` also matches `.../notcom/example/Foo.java`, and it cannot tell two same-named
files in different modules apart — which is precisely the situation duplicate-name handling runs in.

```java
// Good - exact, and the key form both JaCoCo and SpotBugs report locations in
Map<String, File> byRelativePath = indexBySourceRootRelativePath(files, sourceRoots);

// Bad
FilenameUtils.separatorsToUnix(location.getPath()).endsWith(packageName + "/" + fileName)
```

**Convert bytecode names with ASM, not with `replace`.** `org.ow2.asm` is a direct dependency and
`io.codiqo.core.java.JavaBinaryFormat` owns both directions:

```java
// Good
JavaBinaryFormat.getBinaryName(internalName);    // Type.getObjectType(n).getClassName()
JavaBinaryFormat.getInternalName(binaryName);

// Bad
cls.getName().replace('/', '.');
```

### Directory Creation - Use Apache Commons IO

Use `FileUtils.forceMkdir()` instead of `File.mkdirs()`. It creates directories recursively and throws `IOException` on failure instead of silently returning `false`:

```java
// Good
import org.apache.commons.io.FileUtils;
FileUtils.forceMkdir(outputDirectory);

// Avoid - silently returns false on failure
outputDirectory.mkdirs();
```

### Collections/Maps/Arrays - Use Apache Commons

Use `isEmpty`/`isNotEmpty` globally for all collection, map, and array checks:

```java
// Good
if (CollectionUtils.isEmpty(items)) { ... }
if (CollectionUtils.isNotEmpty(items)) { ... }
if (MapUtils.isEmpty(map)) { ... }
if (MapUtils.isNotEmpty(map)) { ... }
if (ArrayUtils.isEmpty(array)) { ... }
if (ArrayUtils.isNotEmpty(array)) { ... }
Collection<String> union = CollectionUtils.union(list1, list2);

// Avoid
if (items == null || items.isEmpty()) { ... }
if (items != null && !items.isEmpty()) { ... }
if (array == null || array.length == 0) { ... }
```

## Comments and JavaDoc

**Write a comment only when it is necessary, and when it is, write it fully.** A comment is necessary when
the code cannot say it: a non-obvious reason, an invariant another part of the system relies on, a trap that was hit
before, a measured number, or external context (a spec, an upstream bug, a tool's documented behaviour). Everything
else is noise and must not be written: restating the code, naming what a well-named method already says, narrating the
next line, history ("changed from X", "now does Y"), or a decorative divider.

**Every comment that is kept is a Javadoc-style block (`/** ... */`), never `//`** — on classes, fields and methods
alike, and inside method bodies. A kept comment is written to be understood by someone who has never seen the change
that produced it, so it covers, in full sentences:

- **what** the constraint or decision is;
- **why** it holds — the cause, with the concrete evidence (the failure that was observed, the number that was
  measured, the issue or spec that defines it), never a date, a customer's or private project's name or a private
  commit hash: the repository is public, and evidence that needs them to stand is not evidence a reader can check;
- **what breaks** if the code is changed without honouring it.

A one-line hint that leaves the reader to reconstruct the reasoning is worse than no comment: either expand it until it
explains, or delete it.

```java
// Bad - restates the code
// Increment counter by one
counter++;

// Bad - obvious Javadoc
/** Returns the user's name */
public String getName() { return name; }

// Bad - a terse hint that makes the reader reconstruct the reasoning
// keeps the loader open
private final Map<ProjectSpec, LanguageProcessorRegistry> registries = new ConcurrentHashMap<>();

// Good - the constraint, the evidence, and what breaks
/**
 * One PMD registry per module, kept open until {@link #close()}. The code blocks returned by parse keep PMD AST nodes,
 * and those nodes resolve types lazily (metrics such as fan-out, generic signatures, annotation checks) against the
 * module's classpath loader long after parse returns. Closing the registry at the end of parse made every later lookup
 * of a class PMD had not loaded yet fail with "AuxClasspathLoader is closed" or silently come back unresolved, which
 * changed fan-out and rendered parameter types as unresolved on multi-module regression commits.
 */
private final Map<ProjectSpec, LanguageProcessorRegistry> registries = new ConcurrentHashMap<>();
```

**No section dividers** — let the code structure speak for itself:

```java
// Bad
// ========== CONSTANTS ==========
private static final int THRESHOLD = 10;
```

## Boolean Checks

Use `Boolean.TRUE.equals()` for nullable Boolean fields:

```java
// Good - safe for nullable Boolean
if (Boolean.TRUE.equals(file.getIsTest())) { ... }

// Risky - NPE if getIsTest() returns null
if (file.getIsTest()) { ... }
```

**Use Apache `BooleanUtils` for combining multiple independent boolean conditions** - even for just 2 conditions:

```java
// Good - clear intent with BooleanUtils for independent conditions
if (BooleanUtils.or(new boolean[]{isDeleted, isEmpty})) { ... }
if (BooleanUtils.or(new boolean[]{condition1, condition2, condition3})) { ... }
if (BooleanUtils.and(new boolean[]{isValid, isEnabled, hasPermission})) { ... }

// Bad - use BooleanUtils instead of operators for independent conditions
if (isDeleted || isEmpty) { ... }
if (condition1 || condition2 || condition3) { ... }
if (isValid && isEnabled && hasPermission) { ... }
```

**Exception:** Keep `&&`/`||` when short-circuit evaluation is required for null safety:

```java
// OK - short-circuit needed: second condition depends on first being non-null
Data data = response.getData();
if (Objects.nonNull(data) && Objects.nonNull(data.getValue())) { ... }

// WRONG - BooleanUtils evaluates all conditions eagerly, causing NPE
if (BooleanUtils.and(new boolean[]{
        Objects.nonNull(data),
        Objects.nonNull(data.getValue())})) { ... }  // NPE if data is null!
```

## Avoid Negated Conditions

**Always prefer positive/straight conditions over negated ones.** Negated conditions (`if (!something)`) are harder to read. Use these strategies in order of preference:

### 1. Use positive-form APIs when available

```java
// Good - positive API exists
if (opt.isEmpty()) { ... }
if (CollectionUtils.isNotEmpty(items)) { ... }
if (Objects.nonNull(value)) { ... }
if (StringUtils.isNotBlank(input)) { ... }

// Bad - negated condition when positive API exists
if (!opt.isPresent()) { ... }
if (!CollectionUtils.isEmpty(items)) { ... }
if (!Objects.isNull(value)) { ... }
if (!StringUtils.isBlank(input)) { ... }
```

### 2. Restructure logic — success case first, fallback second

**Always test the positive/success condition first**, handle error or fallback after. Prefer restructuring over `Boolean.FALSE.equals()`:

```java
// Good - success case first, error is the fallback
try (Response response = client.execute(request)) {
    if (response.isSuccessful()) {
        return parseResponse(response);
    }
    throw new IOException("Request failed: " + response.code());
}

// Bad - testing failure first
try (Response response = client.execute(request)) {
    if (Boolean.FALSE.equals(response.isSuccessful())) {
        throw new IOException("Request failed: " + response.code());
    }
    return parseResponse(response);
}

// Good - wrap method body in positive condition
public void accept(Context ctx) {
    if (ctx.getArgs().isEnabled()) {
        // ... main logic
    }
}

// Bad - negated guard clause
public void accept(Context ctx) {
    if (Boolean.FALSE.equals(ctx.getArgs().isEnabled())) {
        return;
    }
    // ... main logic
}

// Good - swap branches to use positive condition
if (field.getType().equals(boolean.class)) {
    builder = builder.hasArg(false);
} else {
    builder = builder.hasArg();
}

// Good - wrap in positive condition (when body is short)
for (CodeUnitModel codeUnit : file.getCodeUnits()) {
    if (isMethodOrConstructor(codeUnit.getKind())) {
        toReturn.add(mapMethodChange(file, codeUnit, fileContext));
    }
}

// Good - wrap logic in positive null check instead of bare return
private static void populateBonus(Context ctx, Bonus bonus) {
    ctx.setVariable("bonus", bonus);
    if (Objects.nonNull(bonus)) {
        ctx.setVariable("score", bonus.getScore());
        ctx.setVariable("calculation", bonus.getCalculation());
    }
}

// Bad - null-check guard clause with bare return
private static void populateBonus(Context ctx, Bonus bonus) {
    ctx.setVariable("bonus", bonus);
    if (Objects.isNull(bonus)) {
        return;
    }
    ctx.setVariable("score", bonus.getScore());
    ctx.setVariable("calculation", bonus.getCalculation());
}
```

**Exception:** Early return is acceptable when the null case has meaningful work (setting default values for multiple variables):

```java
// OK - null case sets multiple default values before returning
private static void populateReview(Context ctx, Review review) {
    if (Objects.isNull(review)) {
        ctx.setVariable("items", Collections.emptyList());
        ctx.setVariable("count", 0);
        return;
    }
    // ... main logic using review
}
```

### 3. Stream filters — use `Predicate.not()` instead of lambda negation

For negated stream filters (and `removeIf`/`anyMatch` predicates), use a statically imported `Predicate.not()` with a method reference instead of a negating lambda. Compound negations become chained filters:

```java
import static java.util.function.Predicate.not;

// Good - negation is explicit and up front, no lambda variable
blocks.stream().filter(not(CodeBlockEffort::isConfig))...
callers.stream().filter(not(CallerInfo::isTestCaller)).count();

// Good - compound negation becomes chained not() filters
lines.stream()
        .filter(not(cosmeticDeleted::contains))
        .filter(not(movedDeleted::contains))
        .toList();

// Bad - negation buried inside a lambda
blocks.stream().filter(cbe -> !cbe.isConfig())...
lines.stream().filter(n -> !cosmeticDeleted.contains(n) && !movedDeleted.contains(n))...
```

Exception: when no method reference exists (the call takes an argument computed from the element, e.g. `name -> !name.contains("$")`), `Predicate.not` adds nothing — prefer a positive-form API (`StringUtils.isNotEmpty`, etc.) or keep the lambda.

### 4. Use `Boolean.FALSE.equals()` only as last resort

Only use when **both** conditions are met:
- No positive-form API exists
- Restructuring would add excessive nesting (2+ levels) to already deeply nested code

```java
// Acceptable ONLY when deeply nested and no restructure possible
if (Boolean.FALSE.equals(isMethodOrConstructor(codeUnit.getKind()))) {
    continue;
}
```

## Enum Comparisons - Use EnumSet

**Never chain enum comparisons with `||`**. Instead, use a constant `EnumSet` and check via `contains()`:

```java
// Good - EnumSet constant with contains()
private static final EnumSet<RiskLevel> HIGH_RISK_LEVELS = EnumSet.of(RiskLevel.HIGH, RiskLevel.VERY_HIGH, RiskLevel.CRITICAL);
private static final EnumSet<ModuleType> SHARED_MODULE_TYPES = EnumSet.of(ModuleType.CORE_LIBRARY, ModuleType.SHARED_UTILITY);

public boolean isHighRisk() {
    return HIGH_RISK_LEVELS.contains(riskAssessment.getRiskLevel());
}

public boolean isSharedModule() {
    return SHARED_MODULE_TYPES.contains(moduleType);
}

// Bad - chained enum comparisons
public boolean isHighRisk() {
    RiskLevel level = riskAssessment.getRiskLevel();
    return level == RiskLevel.HIGH || level == RiskLevel.VERY_HIGH || level == RiskLevel.CRITICAL;
}

public boolean isSharedModule() {
    return moduleType == ModuleType.CORE_LIBRARY || moduleType == ModuleType.SHARED_UTILITY;
}
```

Benefits:
- More readable and maintainable
- Easy to add/remove values from the set
- `EnumSet` is highly optimized (bit vector internally)

## Switch Statements

**Switch statements on enums must throw on unknown values**, never return null or silently ignore:

```java
// Good - explicit failure on unknown values
switch (changeType) {
    case ADD:
        return FileChangeType.ADDED;
    case MODIFY:
        return FileChangeType.MODIFIED;
    case DELETE:
        return FileChangeType.DELETED;
    default:
        throw new IllegalArgumentException("Unknown change type: " + changeType);
}

// Bad - silent null return hides bugs
switch (changeType) {
    case ADD:
        return FileChangeType.ADDED;
    // ...
    default:
        return null;
}
```

## Optional vs Null

**Prefer `Optional` over returning null** from methods. This makes the contract explicit:

```java
// Good - explicit optional contract
private static Optional<String> extractClassName(String signature) {
    int lastDot = signature.lastIndexOf('.');
    if (lastDot <= 0) {
        return Optional.empty();
    }
    return Optional.of(signature.substring(0, lastDot));
}

// Bad - null return hides optional nature
private static String extractClassName(String signature) {
    int lastDot = signature.lastIndexOf('.');
    if (lastDot <= 0) {
        return null;
    }
    return signature.substring(0, lastDot);
}
```

Exception: When implementing interfaces or working with APIs that expect null.

### NEVER `.orElse(null)`

**`.orElse(null)` is forbidden.** It unwraps an `Optional` straight back into the null it exists to eliminate, so the caller gains nothing and the reader is misled into thinking the value is safe. Consume the `Optional` instead — `ifPresent`, `map`, `filter`, `orElseThrow`, or a real default.

For a builder field that is legitimately absent, set it conditionally rather than passing null into it:

```java
// Good - the field is simply not set when the value is absent
DiagnosticInfo.DiagnosticInfoBuilder toReturn = DiagnosticInfo.builder()
        .ruleId(diag.getRuleId())
        .message(diag.getMessage());

Optional.ofNullable(diag.getSeverity()).map(Mapper::mapDiagnosticSeverity).ifPresent(toReturn::severity);
return toReturn.build();

// Good - consume the Optional at the call site
extractClassName(codeUnit).ifPresent(builder::className);

// Good - a real default, not null
String name = Optional.ofNullable(user.getName()).orElse("Unknown");

// Bad - laundering a null through the Optional API
.severity(Optional.ofNullable(diag.getSeverity()).map(Mapper::mapDiagnosticSeverity).orElse(null))
.className(extractClassName(codeUnit).orElse(null))
Repository git = openWorkTree().orElse(null);
```

If a call site can only accept a nullable value (a language construct such as the try-with-resources resource slot, or a third-party API), restructure so the `Optional` never appears — do not bridge the gap with `.orElse(null)`.

## Exception Handling

**Never swallow exceptions silently**:

```java
// Bad
try {
    riskyOperation();
} catch (Exception e) {
    // silent failure
}

// Good - propagate or handle meaningfully
try {
    riskyOperation();
} catch (IOException e) {
    throw new UncheckedIOException("Failed to process: " + context, e);
}
```

### No Custom Exceptions

**Never declare a new exception class.** Throw the JDK or third-party exception that fits best, preferably one of the
library in use at that spot, such as `IllegalArgumentException` for invalid input. The exception classes that already
exist stay until their code changes for another reason.

An expected outcome that the caller has to tell apart is a return value, not an exception: an `Optional` of the reason,
or a `sealed` result type when there is a result as well (`CommitOutcome`).

```java
// Good
Optional<RejectionReason> rejection = store.register(link);

// Bad - one class per rejection reason, and a catch block for each
public class LinkAlreadyExistsException extends IllegalStateException {}
```

### ExceptionUtils.wrapAndThrow

`ExceptionUtils.wrapAndThrow(err)` always throws and is declared to return a value, so a method that returns one writes
`return ExceptionUtils.wrapAndThrow(err);` and a void method just calls it. Do not wrap the try-catch in `for (;;) {}`:

```java
// Good
public Result apply(Input input) {
    try {
        return doWork(input);
    } catch (Exception err) {
        return ExceptionUtils.wrapAndThrow(err);
    }
}
```

## Avoid Over-Engineering

- Don't add features, refactor code, or make "improvements" beyond what was asked
- Don't add error handling for scenarios that can't happen
- Don't create abstractions for one-time operations
- Three similar lines of code is better than a premature abstraction
- Don't create utility methods with only one usage - inline the code instead. Only extract a method if it's complex enough to warrant it or reused multiple times

```java
// Bad - unnecessary method for single usage
private boolean isValidInput(String s) {
    return StringUtils.isNotBlank(s);
}

public void process(String input) {
    if (isValidInput(input)) { ... }
}

// Good - inline simple logic
public void process(String input) {
    if (StringUtils.isNotBlank(input)) { ... }
}

// Good - extract when complex or reused
private Score calculateWeightedScore(List<Metric> metrics, Map<String, Double> weights) {
    // Complex logic worth extracting
}
```

## HTTP — Netty's Codec, Never Hand-Rolled

**Header names, media types, status codes and query strings come from `netty-codec-http`**, which every module that
speaks HTTP declares (versions from the imported `netty-bom`). Only the codec is used: the loopback servers stay on the
JDK's `HttpServer` with virtual threads, and clients stay on `java.net.http` or OkHttp.

- `HttpHeaderNames` / `HttpHeaderValues` for every header and media type (`.toString()` where an API takes a `String`),
  `HttpResponseStatus.X.code()` and `HttpStatusClass` for statuses, never a literal, a JAX-RS `Status` or
  `HttpURLConnection.HTTP_*`.
- `QueryStringDecoder` reads a query, `QueryStringEncoder` writes one (a form body is the encoder's raw query); never
  `URLDecoder`/`URLEncoder` around a hand split on `&` and `=`. OkHttp's `HttpUrl` builds an OkHttp request's URL.
- A credential is never read out: `RequestAuthorizer.accept` hands its header to the caller, who sets it
  (`credential.accept(request::setHeader)`), and `RequestAuthorizer.bearer` is the one place `Bearer` is spelled.

## Credentials — One Login for Maven and Gradle

**Every call to Codiqo authenticates through `io.codiqo.submit.auth`** (a `CodiqoCredential` is a `RequestAuthorizer`), never a hand-set header:

- `CodiqoCredentials.resolve` is the one lookup: a configured `codiqo.apiKey`, else the browser login stored in
  `~/.codiqo/credentials-<auth host>` (shared by both plugins; `-Dcodiqo.home` moves it), else a key a login stored
  before OAuth, else the browser. Callers with nobody at the terminal (Gradle workers, the index task) pass
  `allowBrowser = false`; the `login` goal and the `codiqoLogin` task create the login.
- The browser login is OAuth 2.1 with PKCE against Better Auth (`/api/auth/oauth2/*`), the same server MCP clients use:
  a native client is registered per login, the redirect is a loopback port, and every token request names the resource
  (`codiqo.resourceUrl`), without which the token is not the JWT the backend verifies. The scopes are
  `BrowserLogin.SCOPES`; `codiqo:llm` and `codiqo:submit` are the ones the backend requires.
- Access tokens live minutes, so `OAuthCredential` refreshes per request and stores the rotated refresh token
  atomically. Build API clients with `CodiqoApiClients.newApiClient`, which authorises each request as it is sent.
- Every local review calls its model (`codiqo.review.baseUrl`, default `RunArgs.DEFAULT_LLM_PROXY_URL`) through
  `LlmRelay`, a loopback relay that refuses callers without its per-review secret. For the backend's LLM proxy it adds
  the credential and the project's code (`LocalReviewRun.PROJECT_HEADER`, `X-Codiqo-Project`, the code the REST API
  names the project by, so a project with an LLM key of its own pays for its reviews) per request; a direct endpoint (a local Ollama daemon) gets its own key, or none, and the whole review
  timeout to start answering instead of the relay's first-byte limit. The relay also sets the review's sampling
  (`reviewTemperature` 1.0, `reviewTopP` 0.95, and no seed) on every chat completion: OpenCode 2.0 sends none of them,
  wherever its configuration puts them (checked on 2.0.20, 2.0.25 and 2.0.32). It used the scoring prompt's 0.0 / 0.8 /
  seed 42 until a coordinator ran one grep 95 times with the same reasoning up to its step cap; 1.0 / 0.95 is what
  GLM-5.3's model card (the coordinator) uses for its tool-using evaluation, and what the reviewers' model was compared
  at, and a fixed seed over a nearly identical context would draw the same tokens again. At 1.0 deepseek-v4.1-flash, the
  coordinator until then, closed its answer's last array with a brace in 2 of 83 reviews (none of 392 at 0.0) while
  that answer was text, so the coordinator moved to the non-flash GLM-5.3 (`LlmModelUsageIntent`). The reviewers, the
  assistant and the server's purposes run on deepseek-v4.1-flash (`:cloud`, whichever revision Ollama serves under that
  tag), which side-by-side reviews of its revision tagged `1214` chose over GLM-5.3-Flash. Scoring keeps `llmTemperature` / `llmTopP` / `llmSeed`. It sets them on the OpenAI SDK's own request body
  (`ChatCompletionCreateParams.Body`, read and written with `ObjectMappers.jsonMapper()`), which keeps every field it
  does not model as OpenCode sent it; its error bodies are the SDK's `ErrorObject`. A chat completion it cannot read is
  refused with 400, since it would leave without that sampling. Write OpenAI JSON with the SDK's
  models, never by hand.
- The relay writes the model's calls to the build progress file (`ModelActivity`, `ProgressStage.modelCalls`:
  `epochMillis MODEL open answered failed lastDataEpochMillis`), which the GitHub Action shows in its status line. The
  Action reads the fields by position: add new ones at the end.
- The relay retries no call to the model: OpenCode retries a failed call itself (ten times, 2 s doubling to 10 s, or the
  answer's `retry-after-ms` up to 15 minutes), and the relay steers that instead of stacking its own retries on it. A
  429 goes back with the current rate-limit round's wait (60 s doubling to 10 minutes, `reviewRelayRateLimit*`), every
  call refused in a round sharing its deadline; after six rounds every call gets a 429 with `x-should-retry: false`,
  which OpenCode does not retry, so the review fails as the provider's (`ReviewVerdict.ProviderFailure`). The only retry left
  is the credential refresh, Codiqo's own login: a refusal that survives it answers 401. A stream cut after the answer started ends with an error event, since its status was already
  sent. A stored login is adopted from disk only when it has this login's OAuth client (another organization's login
  registered another one), and rotated tokens are kept in memory before they are written.

## Local Review — Switches and What Travels

- **`codiqo.review` is the one switch of local mode, on by default** (`RunArgs.reviewEnabled`). On, OpenCode reviews every analysed commit next to the build, in
  the analysis clone (a backlog pays for one review per commit), and always does all of it: the judgment (labels with a
  reason above MECHANICAL, task types, dimensions, senior review, blast radius), the labelling of the analysis's own
  units by id, the triage of the PMD and SpotBugs findings on added lines (`StaticFindings.introduced`; a confirmed
  defect becomes a bug unless the review already reported one on that line, and every verdict places its finding in
  `LocalAssessmentModel.staticAnalysisReview`) and the trace. The server scores such a commit from the assessment alone
  and never builds a prompt. Off, nothing of the review runs and the server excludes the commit (`LOCAL_REVIEW_FAILURE`).
  There are no sub-switches: never add one.
- **Error Prone never fails a commit's build, and its findings are triaged.** `ErrorProneErrorsAsWarnings` (a lifecycle
  participant in the always-injected `codiqo-maven-build-eventspy` jar) appends `-XepAllErrorsAsWarnings` to every
  `-Xplugin:ErrorProne` argument of maven-compiler-plugin and sets `showWarnings` (off, `-nowarn` hides them) in the
  fork's effective model, so the analysis clone's POMs stay the commit's and a released parent is reached too.
  `ErrorProneWarnings` reads the `[WARNING] path:[line,col] [Check] message` lines of each run that passed into its
  verdict (`BuildVerdict.Passed`), `CommitRun` hands the submission context those of every passed run, and
  `FileAnalysisPopulator` attaches them on added lines to their unit as `errorprone` warnings, and the triage judges
  them through Error Prone's `StaticAnalysisLists` row. A project that also sets `-Werror` or `failOnWarning` still
  fails: the extension leaves both alone.
- **Gradle has local mode too** (`codiqoSubmitAnalysis`, on by default, `-Pcodiqo.review…` settings as on Maven): the
  analysis worker runs the commit through `CommitRun` (`io.codiqo.submit.outcome`), the one sequence of a commit's run,
  with Gradle's finished build behind `GradleCommitBuild`: it starts `LocalReviewRun` after the exclusion gates and joins
  it before the submission, with the same exclusions and trace. Both plugins read whose failure a failed build is
  through `BuildFailureClassifier`: a failed download or an unresolved dependency is the environment's, a compiler crash
  halts. Gradle classifies each failed task's whole message chain in the daemon (`BuildFailures`, every cause of a
  multi-cause failure included), before the detail is cut to 4 KB. A failed Test task does not count, and neither does
  a JaCoCo report or an aggregated test report, which read the test runs codiqo caps: a test JVM its timeout killed
  leaves a coverage file JaCoCo's report cannot read, while codiqo's own merge keeps what precedes the cut, and the
  Maven fork never runs the project's jacoco-maven-plugin (`BuildFailures.countsAgainstTheBuild`, which `ModuleBuilds`
  applies too; a task finalizing such a report still counts). It cannot see a timeout, javac's own crash (only its
  console has it) or a crash of a javac run through `forkOptions.executable` (only an exit code), so with a review those
  are scored as the author's broken build; a failed `plugins {}` download fails before any task, so no analysis runs.
  `GradleModelCollector` resolves each module's classpaths while the task graph is built, before any task, so it never
  throws there: a main or test classpath that does not resolve reaches the analysis task as a failure of its own,
  whether or not a task needed it, and skips the Test tasks, whose coverage nothing would read. A module
  `codiqo.excludeProjects` leaves out reports none, though a task of it that fails still counts, as on Maven, whose
  fork builds it; the other configurations only attribute dependencies, leniently, logging what they skip. Any Gradle
  failure the collector meets is reported, never thrown (a dependency that fails its verification throws one of its
  own). Gradle names the repositories it searched for a missing module only once per build, so a later not-found
  report (`ModuleVersionNotFoundException`, `ArtifactNotFoundException`, read from the failure's class, never its text)
  is the environment's when the build searched that module remotely; one missing from a flatDir or file repository
  stays the author's. Each cause a resolve failure bundles, nested ones included, is classified on its own, except a
  module left without a version (`Could not find g:a:.`, which Gradle prints alike for a dependency written without
  one and for one a platform that could not be fetched would have versioned): it takes the verdict of the other causes
  of its failure, the platform's not-found or failed download included, and is the author's when there are none. One
  that names a remote location (an Ivy repository was searched) is judged on its own, and a flatDir jar declared by
  name alone (`Could not find :vendored:.`) has no group a platform could manage and stays the author's.
  `submit-commit-analysis` runs the
  same `CommitRun`, with Maven's two-phase fork and time-machine ladder behind `MavenCommitBuild`.
- **A repository of Node packages has commands instead of a plugin** (`NodeCli` in `node-cli`): no build tool it has can
  run a Java plugin, so `index-commits`, `submit-commit-analysis` and `halt-project` are a plain `java` program started
  in the repository's root, named as the Maven goals are and given the same settings as `codiqo.name=value` arguments.
  `Arguments` hands a command the names of its own, refusing a blank value, and leaves `codiqo.sourceHidden` as it was
  written for `CodiqoAccess` to read; it binds the rest through `Settings`, so a misspelt name is refused. `submit-commit-analysis` runs the same `CommitRun`, with `NodeCommitBuild`
  behind it: the commit's own Node and package manager, a frozen install, then the linter and the tests of the packages
  the commit changed. `codiqo.prepareScript` names a script each of those packages runs first, for a workspace whose
  tests import what a script of its own generates; it is no `RunArgs` setting, since neither plugin has a use for it. A
  commit whose install or tests fail is never a broken build, since its sources are analysed either way; a Node that does
  not start on this machine, and a registry that refuses the install or does not answer, say nothing of the commit and
  end the run. With both `codiqo.ignoreCoverage` and `codiqo.ignoreDiagnostics` on, nothing of it is installed at all.
  Its install, tests and linter run scripts of every package it depends on, so `Command` starts them without any
  variable named `CODIQO_…`, where a CI keeps Codiqo's own secrets; a hash key given as `env:VAR` belongs in one of that
  name. `NODE_OPTIONS`, which a CI sets for the project's tools, reaches these tools alone: a Node process of codiqo's
  own starts through `NodeDistributions.process`, since an option its Node does not know would end every run. Hotspots
  stay off whatever the CI set: they rank the types a module declares, which the analysis of TypeScript does not
  collect. The project is named by the path of its `origin` (`owner:name`, `group:team:name`), or by its folder without
  a remote, never by the root manifest, whose name is optional and may be another repository's too. `AnalyzeCommit` is
  the same run on a developer's machine: it sends nothing and writes the submission and its score into a directory.
- **Uncommitted changes are a commit too** (`analyze-uncommitted-changes`): `WorkingTreeCommit` makes a commit object
  of the working tree through a throwaway copy of the developer's index (a staged new file included, untracked files as
  the run includes them, `.gitignore` respected; the developer's index, files, branches and stash untouched), authored
  by the developer's git identity, which the server attributes an uncommitted analysis by, with HEAD as its parent, or
  none in a repository with no commit yet. The analysis reads it through the commit path like any commit, so renames,
  re-indents and line filters follow the same rules; never diff the working tree on a path of its own. `UncommittedRun`
  (`io.codiqo.submit.outcome`) is the one sequence of such a run: the identity, the working tree's commit, the check that
  it changes a file the analysis reads, the modules, the login, the language server's download, and only then the review
  a submitted run pays for, beside the analysis. It ends in an `UncommittedOutcome`, which the goal turns into its
  success or failure, and it excludes and halts nothing, so keep it apart from `CommitRun`. A review that fails fails the
  goal and sends nothing. The goal builds nothing: it analyses the reactor
  Maven built on its own Java, 25 or newer, and sets `codiqo.javaHome` aside, so a `<jdk>` profile that activates only
  on the project's own JDK is not part of its models. Never rebuild that reactor from its POMs: the session holds what
  they do not (the modules `-pl` selected, properties a build extension set, source roots a plugin added).
- **A build the author broke does not exclude a commit whose review started** (`CommitRun`, `BuildVerdict.isAuthors`):
  with `codiqo.skipOnBuildFailure` on (the default; off, a failed build fails the run), a `BUILD_FAILURE` that is not a
  timeout goes the degraded path (there is no other way to score a failed build), as a source-only submission carrying
  `buildFailure` and the review's assessment, since the reviewers read the code through git. The server scores it by
  rules as a degraded commit (penalties only, no bonus) and counts the failed build as a blocking finding when it
  alerts. A dependency that could not be resolved or a build that timed out is the environment's failure and stays
  excluded (a test run that reached the deadline after its tests started is scored instead, see the held test runs below), and so is a build plugin whose own download failed (`BuildFailureClassifier`, which both plugins apply: the
  failure names a URL and shows a connection error, an HTML page where content was expected, as Spotless did fetching
  the Eclipse formatter from download.eclipse.org's outage page, or Gradle's words for a fetch that failed). A review that fails on such a commit excludes it under its build failure when it failed on the commit, files and
  metrics included, not as `LOCAL_REVIEW_FAILURE`: the server keeps an operator's re-inclusion of a build failure only
  under that category. A review that failed on the provider or on Codiqo's side halts the project, as on any commit.
  A failed compile run carries its compile errors (`compileErrors`: the file relative to the repository, line, column
  and javac's text with the lines it prints below it), from the first, commit-faithful attempt; a later rung's timeout
  keeps them, and a fork that timed out and the test run send none (Gradle's are below). `CompileReportEventSpy` (in the
  always-injected eventspy jar) writes `CompileReport`: each reactor module by `groupId:artifactId:version`, its base
  directory and packaging, the paths its build reads, the modules that can see it and its result. The paths are its
  source roots and resource directories, read when the session starts and again once it built (both kept: a module the
  build never reached has not added its plugins' roots, and a plugin may swap a root for a copy of its own), a
  dependency's `systemPath`, a build filter, a profile's activation file, and every path outside its directory,
  written yet or not, that a plugin's configuration names in an element or an attribute, alone or as a word of a
  longer value (split at whitespace, list separators, `=`, quotes and brackets, an `@` argument file included),
  against the module or, for a word with a separator naming an existing path, against the top of the build. A
  directory the module lies in (the top of the build as a plugin's working directory) is no input. The expressions
  known when the session starts (`${session.executionRootDirectory}`, `${settings.localRepository}`,
  `${project.parent.basedir}`) are filled in; a word that starts with another `${…}` and goes on as a path counts as
  the whole build, an expression alone (`${argLine}`) names none, and the whole value is read only up to its first
  expression. The modules that can see it are Maven's reactor graph plus every module whose POM names it by
  `groupId:artifactId` at any version, in a dependency, a plugin, a plugin's dependency or configuration (two elements
  or one `g:a[:v…]` value), as `annotationProcessorPaths`, `artifactItems` and `<artifact>` do, since the graph links
  only the version the reactor builds. A module whose compiler could not fail (`failOnError` off, `skipMain`, `skip`,
  or a compiler execution bound after `package`, which the compile run never reaches) is `UNCHECKED`, never built. A
  module that failed to compile keeps maven-compiler-plugin's own list, only from plugin 3 (2 parsed javac's text, 4
  throws another exception) running javac through its compiler API in Maven's JVM, without `failOnWarning`, a JDK
  toolchain in the build context, or `forceLegacyJavacApi` (`forceJavacCompilerUse` before 3.13) (otherwise the
  plugin's list can be the warnings). The report is moved into place whole. The plugin reads the report with
  `ReactorBuild`, its own reader: it may use only the constants of an injected jar (eventspy, coverage, surefire, time
  machine), which are `provided` and so absent from its class path at run time, and `InjectedJarsTest` reads its
  bytecode to keep it so (the unit tests see provided jars and pass either way). `CompileFailures.checked` (in
  `submit`, which `CompilerErrors` and `GradleCommitBuild` both call with their own reader) sends the lists when every
  failed module failed on errors it can place in the work tree (a file javac names that is no path
  here, `/C:/…` on Windows, leaves them unsent), the commit that broke the build included, since a later commit's are
  compared with them, and `changesCompiled` when every module that can see a file the commit changed built, with every
  module that can see it or reads a path inside its directory (a sibling's `target/generated-sources`); a `pom` or
  `bom` module the build never reached is taken to compile nothing, so it (a coverage `report-aggregate`) blocks
  nothing, though the modules after it are still walked; one that failed or could not fail counts as any module, since
  a pom module can bind a compiler. The modules that see a file are those of the deepest module directory holding it
  and those reading it from outside their own; every module for a file no nested module holds (`.mvn/`,
  `lombok.config`, a shared generator input) or one of a `pom` or `bom` module (a BOM, a parent); a rename on both of
  its paths. An input with no real path (a symbolic link loop) reads the whole work tree, never halts. On Gradle,
  `ModuleBuilds` reads each project when the task graph is ready, if the run tolerates a failed build
  (`skipOnBuildFailure`, as Maven reads its errors only then): its directory, the source directories of every source
  set the build compiles, every task Gradle says builds the source set's classes being scheduled, and the projects
  whose tasks depend on its own tasks, its downstream as Maven's reactor graph's are. Each directory of a source set
  the build does not compile, an `integrationTest` that `test` leaves out, a dependency's tests or one whose
  `compileKotlin` was excluded, is a module of its own that was never built, whose real path, like an input's, counts
  as the whole work tree when it cannot be read; each included build (`includeBuild`, a `pluginManagement` one too) is
  a module that configures every project, since its plugins apply wherever it lies and its classes are no script a
  name can tell; a project or an outcome that cannot be read leaves the build without compile errors, never fails it.
  Once the analysis runs, it reads how each project's tasks ended and the other projects' files its tasks that ran
  declared as inputs (a generator reading a sibling's API specification, as Maven's report lists a plugin's inputs): a
  directory holding other projects, the root read whole, stands for itself, as does any other directory and a file
  directly in its project's directory; a deeper file stands for its directory, so a deletion is still seen; files
  under a build directory, outside every project, or of a project with subprojects or an included build (seen by every
  project already) are left out; a task whose inputs cannot be read reads the whole build. Each input is placed by
  walking its own ancestors, since a large build's tasks declare thousands of files. Any failed task makes a project
  `FAILED` (Test tasks aside, and the JaCoCo and test reports that read codiqo's test runs; a Checkstyle violation
  counts, since the build then did not fail on compile errors alone). Of the tasks that build code (those that build
  its compiled source sets' classes, compileKotlin as much as compileJava, any other JVM compile task it schedules,
  and in every project any task with work of its own that is no report, verification, copy, archive, Delete or Javadoc
  and waits for no test run: a frontend build, a protoc Exec, a Kotlin Multiplatform compilation), none or one that
  never ran (under `--continue`, one whose dependency failed) makes it `NOT_BUILT`, and one with `failOnError` off
  (Java, Groovy, Scala), or one that takes a source tree skipped by a condition or its switch, `UNCHECKED` (one that
  ran with nothing to recompile counts as checked, and a helper with no source tree, Kotlin's
  `checkKotlinGradlePluginConfigurationErrors`, is skipped on every healthy build and does not count), as is a project
  with a JVM compile task the build does not schedule and no source set owns (an Android variant left out), whose code
  no directory names. A test run and what waits for it (`check`, `build`, a coverage upload) do not count, since the
  tests can hit codiqo's timeout while the code compiled. A project that schedules none of them, leaves no JVM compile
  task out and was configured (the root, a report aggregate, a distribution, a java-platform, a Java project the build
  does not reach, whose source directories are modules of their own) compiles nothing of its own; an Android module
  the build does not reach, or a project configure-on-demand left unconfigured, was not built. One with a task of
  unknown kind that never ran counts as not built: a root task with an action of its own, or a Docker image packing a
  jar, keeps every project it builds on from being held while a project fails, which loses holds but holds nothing
  wrongly. The files of a project with subprojects, which it configures, are seen by every project
  (`ModuleBuild.parent`, as a pom module's are). So is every Gradle build file `FileKinds` names and every `.toml`
  file wherever it lies (`GradleCommitBuild.isBuildLogic`; a `Cargo.toml` as well, which only costs its commit the
  hold): a leaf project's script can configure any project, and Gradle names neither the scripts it applied nor the
  catalogs it read. A failed JavaCompile's `CompilationFailedException` carries javac's whole output on the Gradle
  releases that print it in the failure (8.14.1 and 9.9.3 do, 8.9 only points at the console), which
  `JavaCompileOutput` reads, warnings, notes and blank lines left out, the source line and its caret dropped, and the
  error count checked against the errors read (Gradle counts none past `-Xmaxerrs`, as under Maven); any other
  failure, a classpath that did not resolve included, sends none. Not seen: a task that reads a sibling's file it does
  not declare as an input; a build step that takes no source tree and was skipped by its own condition (a frontend
  build behind an `onlyIf`); a Kotlin Multiplatform target the build leaves out, whose KotlinCompile is no
  AbstractCompile and whose source sets are Kotlin's own; a task that never ran (its own dependency failed), whose
  inputs are not asked, since resolving them from the analysis would resolve other projects' configurations, which
  Gradle refuses or warns about and which can start a download; and one that reaches a sibling's task only through an
  artifact transform (`TaskExecutionGraph.getDependencies` lists only the task nodes right before a task; a JVM
  compile task reads its classpath directly). Three routes stay open by decision: a symbolic link among a module's
  inputs or inside a source root (a change to the link or to
  the files behind it may reach a module that does not count as reading them), a pom module the build never reached
  that binds any compiler, and a third-party compiler that passes despite errors (AspectJ's `proceedOnError`); each
  only holds a commit that should have been scored as its own broken build, and the hold can be excluded. A failed
  build leaves code unchecked (Maven skips the modules after the failure, a module whose main code fails never
  compiles its tests, javac stops short in a compilation with errors), and only then can the list not hide an error of
  the commit's own. The server compares a commit whose changes compiled with its nearest built first-parent ancestor's
  errors (past commits with nothing to analyse), by file and message, and scores and holds one whose every error the
  ancestor already had as `INHERITED_BUILD_FAILURE`, as it holds an unhealthy test run: the break is the ancestor's. A
  revert whose build failed carries its errors on its exclusion too.
- **A run that fails on codiqo's side halts the project** (`ProjectHalts`): it submits nothing, so the next scheduled
  run would pick the same commit and pay for its review again every hour. `submit-commit-analysis` and the Gradle
  worker post the failure as the project's halt (`POST /api/v1/projects/{projectId}/halt`, the first halt is kept);
  while halted, `listMissingAnalyses` lists nothing and carries the halt, the index step fails with
  `ProjectHaltedException`, and a submit refuses before its review starts. An administrator resumes the project in
  codiqo-web. An interrupt is not a failure and halts nothing, and neither is a build the author broke with
  `codiqo.skipOnBuildFailure` off (`CommitBuildFailedException`): halting would hold the commit that fixes it. A module whose tests ran without the JaCoCo agent is such
  a failure, never a `BUILD_FAILURE`: `UninstrumentedModuleGuard` (a `MojoExecutionListener` in the coverage injector)
  fails the fork at that module and names it in `codiqo.jacoco.uninstrumentedReport`, and an agent that does not
  resolve fails `requireCoverageAgent` before the review starts. A halt also stops the whole CI run: the plugin appends
  `epochMillis ABORT cause trace` to the build progress file (`ProgressStage.abort`), and the GitHub Action, which
  already watches that file, ends its loop whatever `stop-on-first-failure` says and shows the cause in the log, the
  `abort-reason` output and the job summary. A module that runs its tests in the build JVM
  (`forkCount=0`) fails the compile run in `JacocoAgentInjector.requireAttachable`. A javac or Error Prone crash in the compile run
  (the test run prints the tests' own output) is a system failure too, never the author's build failure, as is a fork
  JDK with no compiler (plexus-compiler's `No compiler is provided in this environment`, read from the build since a
  project compiling through maven-toolchains-plugin builds on a Java runtime), and so is a fork whose JVM could not start (Maven printed nothing, the launcher's last words `Error: Could not create the Java
  Virtual Machine.`) when the fork's JDK refuses `codiqo.forkMavenOpts` or the inherited `MAVEN_OPTS` on their own
  (`Maven.refusesForkOptions`), most often over an option the older Java of `codiqo.javaHome` does not know; the halt
  names the refused options without their values. One that starts on them alone failed on the commit's own
  `.mvn/jvm.config` and is the author's build. A test run where at least `testFailureHoldShare` (0.75) of at
  least `testFailureHoldMinTests` (20) executed tests failed does NOT halt: such a run cannot tell a commit that broke
  what its tests share (a test bootstrap, a fixture) from an environment the analysis cannot rebuild, and halting stopped
  the whole project on one commit's own defect. The commit is reviewed and scored as usual, `TestRunModel.heldReason`
  carries `TestRuns.heldReason`, and the server stores the scored commit excluded as `UNHEALTHY_TEST_RUN` until someone
  who may include it accepts the score in codiqo-web. `codiqo.testFailureHoldShare` / `codiqo.testFailureHoldMinTests`
  (Gradle `-P`, action inputs `test-failure-hold-share` / `-min-tests`) override them, and a share of 1 or more turns the
  check off. A test JVM that ended before its tests finished is held the same way (`TestRecords.cutOff`): the per-test
  timeout is JUnit's `timeout.default` on the test's own thread (`SAME_THREAD`, so Spring's test transactions and mock
  users stay where they were set up), a test stuck in something that ignores the interrupt runs until the test-run
  timeout kills its JVM, and codiqo's test agent (`codiqo-test-agent`, attached ahead of JaCoCo on both plugins) has by
  then written that JVM's coverage and recorded where its tests were, which the held reason names. surefire's limit is
  capped below the build's deadline (`forkTimeoutSeconds`), so surefire usually ends that JVM and the build finishes; a
  test run the deadline still kills after its tests started is scored from what it wrote and held the same way
  (`TestRuns.cutShort`, which `MavenFork` applies). Hidden-source mode drops where the tests were last seen, and a hold share of 1 or more
  turns this hold off too. A run that
  fails after the server accepted its submission has scored its commit and halts nothing. A review that failed on the
  provider or on Codiqo's side halts under the review verdict's reason, the provider's failed answers kept whole at its
  end. One commit's run, its halt window included, is `CommitRun` on both plugins.
  The action calls `halt-project` for a submit step that died outside the JVM (deadline, OOM kill). Which failures halt
  nothing is one rule for both plugins, `ProjectHalts.haltsNothing`.
- **A run that cannot download what it needs stores nothing** (`DownloadFailedException`, which `Fetch` and the
  language-server lookup throw): no halt, no exclusion, no submission, and no `ABORT` line, so the GitHub Action fails
  the commit and the job without halting the project, and the next scheduled run tries again. `CommitRun` downloads
  what every registered language's analysis starts (`LanguageSupport.downloadRuntime`, which the registry's
  `DefaultLanguageProcessors.downloadRuntime` runs for each) through its `LanguageStarter` before the review starts
  (Maven once the compile run proceeded, Gradle before `startReview`), so a failed download is never paid for. The
  default language server comes from codiqo's own GitHub release, never from download.eclipse.org:
  `RunArgs.JDTLS_MIRRORED_VERSION` / `_ARCHIVE` / `_SHA256` name the build,
  `JdtlsDownload.archive` downloads it from the release `jdtls-<version>` on codiqo/codiqo and checks its SHA-256 before
  it enters the cache (a file that differs is a failed download). Upgrading the default means uploading the new
  build, unmodified, to a release of its own (EPL-2.0 permits it; the release notes name the source and the licence)
  and changing the three constants, and `jdtls-core.version` in the root POM, the server's jar the extension compiles
  against, to the same release; neither plugin declares a default of its own. Any other `jdtlsVersion`, and the snapshots channel, still come from
  download.eclipse.org: a pinned milestone already in the download cache (`~/.cache/fetch`, which the action caches)
  is used without asking (`RunArgs.pinnedJdtlsArchiveName`), and `latest.txt` must name exactly one archive
  (`RunArgs.jdtlsArchiveName`).
  During an outage download.eclipse.org answered every path with a 200 "Temporary shutdown" page; the page was taken
  for the archive name, the download failed on an HTTP/2 stream reset, and thirteen projects were halted. Only the
  host's part is a failed download (the request, its status, reading the body); a cache that cannot be written is an
  ordinary failure and halts, since every later run on that runner would fail the same way.
- **A commit with nothing to analyse is never built** (`CommitExclusions.beforeBuild`, right after the analysis
  checkout): when git (`JGit.changedFileNames`, a root commit against the empty tree) shows no file of a registered
  language and no supported config file, the commit is excluded as `NO_ANALYZABLE_DIFF` with its diff-only file models
  (`CommitRun`), so the backend still records what changed. Built first, 217 such commits in 30 days ran a whole
  build and test run only to be excluded, and a repository's first commit (a `.gitignore`, no `pom.xml`) failed to build
  and was excluded as `BUILD_FAILURE`. No changed file at all is a shallow-clone boundary, left to the after-build
  `INCOMPLETE_HISTORY` gate. Gradle builds before its worker starts, so the daemon asks the same rule while the task
  graph is ready (`AnalysisEngine.nothingToAnalyse`, `CodiqoGradlePlugin.skipWhenNothingToAnalyse`) and skips every
  task but the analysis for a run that names its commit (`codiqo.commitId`); the worker decides again and records the
  same exclusion, and a check that fails builds the commit as before.
- **The Maven fork builds twice** (`BuildPhase`): `clean package -DskipTests` (with the time-machine ladder; package, not test-compile, so a sibling module's packaged artifact exists), then `verify`
  without `clean` at the offset that compiled, within what the compile run that compiled left of `buildTimeout` (each
  ladder rung has a whole `buildTimeout` of its own). The review starts in between
  (`CommitRun`): after a compile that passed, or one the author broke (degraded); a compile that failed on the
  environment starts none. The test run keeps the compile run's pinned snapshots and adds its Error Prone findings to
  the compile run's. The JUnit reports become the submission's `testRun` (`TestRuns`): counts, skipped tests, test time,
  each run's duration and the whole analysis's. Gradle builds before its worker starts, so its worker checks coverage
  before it starts the review (`GradleCommitBuild.compile`), and reads the reports beside it.
- **How a review ended is its review verdict, settled where it failed** (`ReviewVerdict`): `ReviewSettlement` decides it from
  what each session left behind (how its turn ended, its answer, the relay's count), called by `LocalReviewer` and the
  wait in `LocalReviewRun.attachTo` at the site that fails, never from the type of the exception a failure surfaced as, and `CommitRun` is the one place both plugins apply it. A turn OpenCode ended with an
  error is the provider's unless the error follows from what the commit asks (`COMMIT_TURN_ERRORS`: an invalid
  request, a content filter), so an error type a new OpenCode version adds halts rather than silently excludes
  (`TurnTest` pins every type OpenCode 2.5.1 ends a turn with; diff `session/to-session-error.ts`, `session/runner/step.ts`, `session/runner/llm.ts`, `session/execution/restart.ts` and `session/compaction.ts` on every bump). A refused
  answer, a turn the model ended without the answer call, an answer Codiqo could not read (it fails the same way on
  every run) and a coordinator that started no reviewer are the commit's. A session cut off at its step cap, a turn
  that did not end within `reviewTimeout` and a review its caller stopped waiting for (`LocalReviewer.longestReview`)
  are unanswered (`ReviewVerdict.unanswered`): the provider's when the relay counted a provider failure during the
  turn that lost the answer (`LlmRelay.providerCount`, taken before and after it: a 429, a 5xx, an end point it could
  not reach or an answer cut short after it started, never a request the provider only refused, 400, 413 or 422), the
  commit's otherwise. The coordinator's turn spans the review up to it, and the parallel reviewers run within it and
  share the relay, so their failures cannot be traced to one call, and neither can those of triage batches running at
  the same time; the labelling turn counts only its own. Everything else is Codiqo's: a relay, answer server or
  OpenCode that would not start, connect or answer, a session that could not be created, a tag vocabulary the server
  cannot give after its retries, a trace that cannot be written after a review that succeeded, and a bug.
- **Only a review that failed on the commit excludes it** (`LOCAL_REVIEW_FAILURE`, the error as the exclusion's
  detail): submitting it without the review would hand its judgment to the prompt, and leaving it unsubmitted would
  make the next run pay for the review again. Deleting the analysis retries it. A review the provider failed halts the
  project instead (the review verdict's reason, with the provider's failed answers whole at its end, is the halt's): it
  is no judgement of the commit, and an excluded commit would stay unscored for good. "Resume and retry" reviews it
  again. A review that failed on Codiqo's side halts the project too, and an interrupt is the run being stopped, which
  halts nothing. A failed labelling, triage or failed-tests turn and a reviewer answer that is not JSON fail the review as well:
  none of them falls back to a review that judges with less.
- **A failed review names a failing provider.** `LlmRelay` counts every answer of the model's end point that was not
  a success, retried ones included, by status, and `LocalReviewer` appends them to the error of a review that fails
  while the relay is open: `local review failed: session ses_… did not end its turn within PT2H30M; the LLM provider
  answered 429 482 times and 504 once during the review`, since a turn that timed out says nothing of the provider on
  its own. The
  relay also reads the first 4 KB of each 429's body, which still goes on whole to OpenCode, and quotes the provider's own words and its `Retry-After` and
  `x-ratelimit-*` headers in the round's log line and in that summary (`; its last 429 said: ...`), so a halt tells a
  short rate limit from an exhausted usage quota.
- **Every review leaves a trace**: `ReviewTrace` writes the coordinator, its
  sub-agents (listed again at the end, since a failed review never listed them) and the labelling and triage forks, each
  session's own messages as OpenCode recorded them (a fork's copy of the coordinator's history is left out), tool calls with input and status, every tool output cut to 4,000
  characters, to `codiqo-review-trace-<sha>.json` in `codiqo.review.traceDirectory` (the build's `target/codiqo`; the
  `review` goal writes beside its report; the GitHub Action puts it with the logs it redacts and uploads). It is written
  after the review, before `OpenCodeServer.close()` deletes the home and its session database, and also while the
  review is being cancelled (the interrupt is held back for those local reads). A trace that cannot be written fails a
  review that succeeded; on a review that failed it is attached to the review's error as suppressed, never thrown in
  its place. Every submitted commit with a local review sends it as the staged upload's `review-trace` part (JSON as
  written, `AnalysisSubmitter.putReviewTrace`), so the commit page can show what the review did. It is retried like
  every other part (`ApiRetry.call`), and a refused, unreadable, missing or oversized (`RunArgs.REVIEW_TRACE_MAX_BYTES`)
  trace fails the submission; a single-request submission carries none. Its tool outputs are what the agents' commands
  printed, files that hold secrets included, and the Action redacts its logs only after the submission, so
  `SecretRedaction` scrubs every string of the trace first (the variables the Action names, variables named like
  secrets, the credentials of `~/.m2/settings.xml` (`MavenSettingsSecrets`) and those of npm's user configuration
  (`NpmrcSecrets`), both `~/.npmrc` and the file `NPM_CONFIG_USERCONFIG` names, plain and as a URL, JSON, XML or Base64
  writes them). The server keeps it 90 days and shows it only to those who may act on the commit.
- **A failed build's reason and detail are scrubbed by the same rules** where they are sent (`AnalysisSubmitter`, for the
  submission's `buildFailure` and for an exclusion), as a halt's are: a plugin that cannot reach a registry prints its URL
  with the password. Whatever shortens such a text does it through `BuildFailureClassifier.detail`, which scrubs it first,
  since a password cut in half matches no secret. Compile errors are sent as they are, since they quote the source and the server compares them.
- **The build's secrets reach neither the agents' environment nor the model**, by the same rules (`SecretRedaction`):
  `OpenCodeServer.closeEnvironment` starts OpenCode without the variables that hold or contain one, and `LlmRelay`
  takes their values out of every chat completion, and those of the same files, since reviewers print
  `~/.m2/settings.xml` with its registry passwords. A word in one case (`postgres`) or a path of this machine stays in a
  chat completion, where masking it would falsify the code under review. Not covered: a secret in any other file, a proxy
  variable's credentials that no other variable holds, a variable only the repository's own `.npmrc` names and whose own
  name does not say that it holds a secret (the Action takes its name in `redact-env-names`), a token that stands in a URL
  as the user without a password, a client key that an `.npmrc` holds itself (`key`), a password under eight characters
  that does not mix both cases and digits, and what an agent's command does with a file it reads.
- **The review reads no OpenCode record.** `LocalReviewer` drives its review sessions through `ReviewSessions`, which
  `ReviewAgents` starts from the relay, the review's answers (`ReviewAnswers`) and the naming rules: OpenCode's adapter,
  `OpenCodeSessions`, reads how a turn ended (`TurnEnd`), which turn errors the commit causes (`COMMIT_TURN_ERRORS`),
  whether a turn ran out of time and which part of a message is a tool's output, and `OpenCodeAnswerServer` speaks MCP
  to OpenCode: its JSON-RPC, its secret, the session a call's `_meta` names and the `codiqo_` prefix of every tool name
  (`ReviewAgents.calledName`, which every refusal and failed review names a tool by). `LocalReviewTest` runs whole
  reviews with scripted agents (`ScriptedAgents`), which call `ReviewAnswers` directly by names of their own, through
  the review's real answers and relay. A new OpenCode record format or MCP detail is read in the adapter, never in the
  review.
- **The review knows no language.** What it needs from one comes from that language's module through
  `io.codiqo.api.review.ReviewLanguage` (`JavaReviewLanguage` in lang-java, listed by
  `DefaultLanguageProcessors.reviewLanguages()`): the rule telling reviewers how to write a unit's signature (the
  prompt carries the rules of the languages the commit changes), how that text and an indexed unit reduce to a
  `UnitName` (member, plus the path of containers that tells units of one name apart, an anonymous class being a
  step that matches any written name), which tools' findings the triage judges, and whether the agents are told that a
  change of behaviour its author explained is no defect (`acceptsExplainedChanges`, on for TypeScript and JavaScript
  only, and for a commit only when every registered language it changes accepts it). `ReviewLanguages.of` resolves a
  file by extension; a file of no registered language matches labels by the exact name, adds no naming rule and has
  nothing triaged. Never parse a signature, a descriptor or a path convention in `llm`: add it to the language. The
  reviewers' own labels are matched to units by name, exact match first, then loose, then sole candidate
  (`LocalReviewModels.matchBlockCategories`), only to compare them with the labelling turn's, which labels the units by
  id. A triaged tool needs a row in `StaticAnalysisLists`, the one table of the static analysis review's per-tool lists.
- **A reviewer answers `unitLabels`, `observations` and `notChecked` beside its bugs** (`ReviewerAnswerKind`).
  `unitLabels` holds only label objects (`{"file","signature","category","reason"}`); it is not the scoring response's
  `blockCategories`, which reviewers read as the topics of their review and filled with sentences. A string entry
  is refused, and so is an answer with no `unitLabels` (a reviewer with no units sends `[]`).
  A reviewer's answer is its first accepted `codiqo_submit_review` call (`ReviewAnswers`): the subagent tool continues a
  reviewer through its `sessionID`, and the coordinator did so after a reviewer had answered in 6 of 194 reviews, with
  a no-op prompt ("noop", "reply with an empty report", "answer yes or no") whose reply, read as the newest answer,
  failed one review and silently emptied two reviewers' reports. A later call changes nothing and is logged as a
  warning. A reviewer cut off at its step cap and continued gives its review in its second turn, its first call.
- **The coordinator writes the blast radius flat, as `moduleImpact`**: `signatureChanges` is the list of changed
  signatures, with `hasBreakingChanges` and `breakingChangeType` beside it (`CoordinatorAnswerKind`'s
  `FlatBlastRadius`, read through its assessment mix-in). Asked for the nested `signatureChanges` object, GLM-5.3 wrote
  it as the list in 2 of about 100 reviews and failed them. `LlmScoringResponse` keeps the nested object everywhere
  else, the server included.
- **The coordinator's prompt ends its answer's description with every field the schema requires**, read from the schema
  (`requiredFields`), since the prompt describes the answer in parts.
- **No required field of the coordinator's answer but the bug lists sorts before `minor`.** GLM-5.3 writes a call's
  fields in alphabetical order, but often starts at `blocking` and goes on through `major` and `minor` in one go, so
  `blastRadiusAnalysis`, which sorts right before them, was regularly left out, the call refused and the answer
  repeated. Listing the required fields in the prompt did not help, and neither did `callerImpact`, which sorts between
  the lists. The answer names it `moduleImpact`, and the assessment mix-in reads it back into
  `LlmScoringResponse.blastRadiusAnalysis`.
- **The coordinator's `qualityDimensions` is an object keyed by dimension name**, and `assess-coordinator` shows one
  entry of it. Asked "for each of architectureImpact, …: {score, rationale, qualityGateMet}" without the wrapper,
  GLM-5.3 wrote a list in 2 of 48 reviews (once of single-key objects, once of nameless score objects whose dimension
  cannot be known), and each failed the read.
- **Every answer is a tool call** (`AnswerTool`), taken by `ReviewAnswers`, which OpenCode reaches through
  `OpenCodeAnswerServer`, a loopback MCP server beside `LlmRelay` (both are a `LoopbackServer`, each with a secret of
  its own): `codiqo_submit_review` (reviewers),
  `codiqo_submit_answer` (the coordinator), `codiqo_submit_labels`, `codiqo_submit_triage` and
  `codiqo_submit_test_failures` (the forks). The
  coordinator reads its reviewers' reviews with `codiqo_reviewer_reports`, since the subagent tool hands it only the
  text of a reviewer's last message: each review with its session, and without its `unitLabels`, which come only with
  `unitLabels: true` (the labelling turn's starting point). OpenCode cuts a tool's output at 51,200 bytes by default,
  and five reviews of one commit were 36,000 characters, 21,000 of them labels. `codiqo_submit_answer` is turned away
  until the coordinator has read every review submitted. Nothing an agent writes as text is read. A text answer had to be found in whatever the model wrote: GLM-5.3 put "Step N of M"
  into the text of about 80% of its messages and prose before about 65% of its answers, and in 2 of about 85 reviews,
  after the prompt already said an answer's text begins with `{`, its last message held only prose ("All checks are
  done…", "… Final answer:") with the JSON left in its reasoning, which failed the review. OpenCode 2.1 names the
  calling session in each call's `_meta["ai.opencode/sessionID"]`, names an MCP tool `<server>_<tool>` (its permission
  action too), and offers MCP tools through Code Mode, a script in an `execute` tool, unless the server sets
  `codemode: false`, as the review's does (checked on 2.1.1 and 2.1.2). The review waits until OpenCode lists the server
  as connected (`OpenCodeClient.awaitMcpConnected`, `GET /api/mcp`) before it starts, so a server OpenCode cannot reach
  costs nothing. The shared `answer-rules` are part of every answered prompt, the labelling and triage turns' included.
- **The build's failed tests are explained in one fork beside the first triage round** (`LocalReviewer.triage`,
  `TestFailuresAnswerKind`): `TestRuns` keeps the first `MAX_FAILED_TESTS` (30) failed tests with their output cut to
  2,000 characters, its start and its last `Caused by:` lines kept, `CommitRun` hands them to `LocalReviewRun.attachTo` with the test run, and the turn gives
  each a cause (`commit`, `other`, `unclear`) and a reason. No failed test, no turn, and none for a project that hides its source, which
  sends no digest. It runs beside the batches because the GitHub Action's deadline leaves the follow-ups 30 minutes. The result is part of the digest,
  after the run's counts, and never a bug: a test an intended change left behind fails as well as one that caught a
  defect. The turn runs after the review, not as a tool the reviewers can ask, since the review usually ends before the
  tests do. Reviewers are told the tests are the build's, so `notChecked` never says they were not run. The review of
  uncommitted changes, the `review` goal and a commit whose build failed have no test run and get neither.
- **The triage judges `RunArgs.reviewTriageBatch` (50) findings per turn, each batch in a fork of its own**, since a
  session gives one answer and one step's output ends at `reviewOutputLimit`: the one turn asked to judge the hundreds
  of findings of a commit that brought in generated code left findings without a verdict and excluded the commit.
  `reviewTriageParallel` (4) batches run at a time, which shortens the follow-ups, since the GitHub Action's deadline
  leaves them 30 minutes; nothing caps the rounds. Batches that failed differently settle as the provider's failure when
  one failed on the provider, as reviewers do. `FindingTriage` collects the batches' verdicts, usages and answers in the order of the batches; a
  batch that fails fails the review, and `LocalReviewer.longestReview` counts one review timeout per round.
- **A review lasts until every reviewer has reported, in the foreground or the background.** OpenCode 2.3 runs every
  subagent in the background (its tool has no `background` input any more): the call returns at once and tells the
  model to end its response, and each reviewer's report, put in the coordinator's inbox, wakes it for a new run. Its
  wait route covers one session's own run, and no route waits for a session's tree, so `OpenCodeSessions.awaitTurn`
  waits until no session of the tree is running (`GET /api/session/active`), looked at twice with the session unchanged:
  a reviewer stays running until its report is in the inbox and the coordinator woken, which makes it running in turn.
  Once the session answered, the first look with nothing running ends it. The subagent jobs and the inbox are not read:
  a subagent job or report OpenCode failed to deliver would hold the turn to its timeout. On 2.3.0 a review that trusted
  the wait failed in 27 s, the coordinator having ended its first response, and every commit would have been excluded.
  The shell jobs are read (`OpenCodeClient.backgroundShells`, `GET /api/experimental/job?kind=shell`), before the
  running sessions, since OpenCode wakes a session with a command's result before it drops the command's job. OpenCode
  2.3.2 moves a shell command still running at its two-minute timeout to the background instead of stopping it and
  tells the agent to end its response, so a reviewer waiting for one runs nowhere, and a wait on the running sessions
  alone ended the turn at its first quiet look and lost that reviewer's review (5 of 22 local review traces ran a
  command past the timeout, a `grep -r` through `~/.m2` or a `find /`). A session waiting for such a command keeps an
  unanswered turn open, looked at every `RunArgs.REVIEW_SHELL_POLL`, and a subagent waiting for one holds the answer
  below; an answered turn does not wait for one, since the hold already waited for every subagent still at work.
  OpenCode never stops a command it moved to the background, so the review stops one that has run
  `RunArgs.REVIEW_SHELL_LIMIT` (10 minutes) from its start (`DELETE /api/shell/{id}`), which ends it with an error
  that wakes its agent: of 4,967 traced commands the longest that finished took 66 s.
  Only the coordinator's answer carries bugs, so `ReviewAnswers` holds that answer inside its call (OpenCode allows an
  MCP call 12 hours) while a subagent it started still runs without having submitted a review
  (`ReviewSessions.runningSubagents`), polled every `RunArgs.REVIEW_HOLD_POLL` for at most `reviewTimeout` from when the
  answer was asked for, so never past the coordinator's turn; the answer then meets the usual refusal of one given
  before every review was read. A subagent that already submitted is not waited for. Running out of that time, or
  OpenCode unable to say which subagents run, turns the answer away without counting against its attempts; a
  coordinator whose turn then stopped or was cut off without being taken is Codiqo's failure, while a turn that ended
  with an error is settled by it (it names the provider) and one that ran out of time is unanswered. A review with bugs
  submitted after the coordinator's answer, checked after its turn and again after the forks', fails the review rather
  than lose them; one without bugs loses nothing, its labels and observations being collected with the others. OpenCode delivers a report to a coordinator busy in that call without waiting
  for it (the run coordinator's `wake` only marks the busy run), so the hold cannot wait on itself. The prompt forbids
  setting a subagent call's `background` option, which OpenCode 2.2.7 still offers and where a report reaches the
  inbox only after its subagent stopped running, asks the coordinator to end each response at once until every reviewer
  has reported, and every agent never to run a shell
  command in the background (the shell tool takes `background` on 2.2.7 to 2.5.1): such a command is waited for, and
  stopped at the limit, as one that outlived its timeout is. OpenCode 2.3 starts the step count again from 1 at each report that
  arrives as a message of its own, so the step cap bounds each response and `reviewTimeout` the whole review.
  `OpenCodeClient.requireBackgroundRoutes` refuses an OpenCode without either route (the job listing came in 2.2.6)
  before any agent runs.
  The same code runs OpenCode 2.2, whose subagents ran in the foreground inside the coordinator's run. Start no further
  subagent once the reviewers reported: in 1 of 48 reviews GLM-5.3 started a second "verification" subagent after its
  reviewer had reported.
- **A wrong answer is refused within its turn, never repaired.** Each answer tool's `AnswerKind` holds its schema, its
  read and its checks against the commit: `CoordinatorAnswerKind` (findings, assessment, and a work split with areas
  and paths), `ReviewerAnswerKind`, `LabelsAnswerKind` (one label with a known category per listed unit; the reviewers'
  labels are never applied) and `TriageAnswerKind` (one verdict per listed finding).
  OpenCode checks a call's arguments against the kind's schema (which requires what the prompt asks for), and
  `ReviewAnswers` then reads them through the kind; `ScriptedAgents` checks every scripted answer against the same
  schema. The read must take every well-formed answer its schema lets through, which `AnswerKindsTest` samples per
  kind; it may be more lenient than the schema, and it refuses what the schema cannot express. A refused call is
  answered with what is wrong, by the answer's own path (`unitLabels[0]: …`, or the list for a problem of no single
  entry, `labels: U5 has no label`), and the agent calls again in the same turn; after `reviewAnswerAttempts` (3) refused
  calls the answer stays refused. A call to another answer tool than the session's (a fork carries the coordinator's prompt) is
  turned away without counting. `ReviewSettlement` settles every session the same way, in this order: an
  accepted answer stands, whatever the turn did after it (the closing sentence is one more model call); a turn
  OpenCode ended with an error fails with that error, a refused call before it included, since OpenCode has already
  retried the provider by then; a refused answer, and a turn the model ended on its own without the call (the old
  prose-only answers), are the commit's failure; a session cut off without either, at its
  step cap, is unanswered, and so fails the review (the coordinator retries no area), as a coordinator that started no
  reviewer does. Codiqo itself never repairs an answer, reads one leniently, or sends a
  correction turn, a fork asked for a final answer or a resume prompt: fix the prompt or the schema that let the shape
  through.
- **The step caps are guards, not budgets** (`reviewCoordinatorSteps` 128, `reviewReviewerSteps` 256). An agent that
  reaches its cap is lost: a reviewer's next tool call is refused and it never answers, and a coordinator gets
  OpenCode's own max-steps instruction, which "overrides all other instructions" and asks for a prose summary instead
  of the answer call. Both prompts therefore carry the same STEP BUDGET: count each step in the reasoning ("Step N of M"), spend them
  economically, stop calling tools `STEPS_RESERVED_FOR_ANSWER` (8) before the cap, and never end on a plan. The
  coordinator also starts every reviewer before it reads any code: one that reviewed production files itself first
  reached its cap of 40 while checking the reports. The time limits follow the caps: `reviewTimeout` is 150 minutes
  (about 65 for a healthy provider at the caps' stop steps; on OpenCode 2.3 each report starts the coordinator's count
  again, but a response a report starts before the last one ends at once, so its own steps still add up to about one
  cap), and codiqo-action raises the per-commit deadline to the
  review limit plus 30 minutes for the follow-ups, 180 by default (`REVIEW_PLUGIN_DEFAULT_MINUTES`); change them
  together, or the outer deadline kills the analysis before the review can time out on its own. The reviewer's whole answer format is stated once, at the end of
  its prompt (`ANSWER FORMAT`), and overrides any format a task describes, so the coordinator's task prompts name paths and purpose, never an answer
  shape. It holds for a task that says it is not a review too, and the coordinator starts a subagent only to review an
  area: GLM-5.3 once started one with "Reply with the single word: done" after its reviewer had reported, and the
  `done` it got back excluded a commit whose review was complete. `notChecked` holds up to three notes
  each on what a reviewer could not verify (an external artifact, a refused command), `[]` when it checked everything.
- The reviewers' `observations` and `notChecked` are collected from their own answers (`LocalReviewer.reviewerAnswers`,
  de-duplicated, capped by `RunArgs.reviewMaxObservations` / `reviewMaxNotChecked`), and `LocalReviewModels.toModel`
  writes a Markdown `reasoning` digest (the coordinator's areas, the
  observations, **Not checked**, the triage, the test run) that the commit page shows. `notChecked` travels only in the digest.
- The agents run with the permissions of OpenCode's own built-in `explore` agent (`OpenCodeReviewConfig.EXPLORE_ALLOWED`,
  read from the 2.0.25 binary: deny all, then any shell command, the file tools, outside directories and fetching a web
  page), with `.env` reads denied instead of asked (an `ask`, and a call no rule matches, hangs a headless review),
  without the preset's `websearch` (OpenCode asks a person for the search provider first, and the unanswered form fails
  the call after a minute, read from the 2.5.1 binary) and with one short
  addition, `DENIED_SHELL`: the git writes and builds (`mvn`, `gradle`) that would change the analysis clone while the
  commit's own build runs in it. OpenCode has no shell deny list of its own. Keep it to that: never add flags or reading forms
  to it, since every addition refuses commands the reviewers need. Each agent may call its own answer tools, and the
  `codiqo_find_*` code lookups (`NavigationTool`) when the review has them; the coordinator's answer tools include the
  forks', since a fork runs with the coordinator's permissions, and it alone may call `codiqo_reviewer_reports`. The prompts state the rules
  (`opencode/tools`). Convention
  files are fenced with `PromptFences`' markers, which `ConventionGuidance` strips from every file.
- What the model writes is checked before it is sent: a bug without a title or description and a dimension score off
  the 0-10 scale are left out, since the server would reject the whole submission over them.
- **Every default lives in `RunArgs`.** The review's settings are `transient` `review*` fields (local to the run, never
  in the submission), and `LocalReviewer` reads them from `RunArgs` itself. Only what the run supplies is passed
  beside it: the convention guidance, the project's `ReviewTags` and a `ReviewEndpoint` (base URL, key, credential),
  which the relay swaps for its own loopback URL and secret. `ReviewTags` are the tags the project's scored commits
  carry most (`GET /api/v1/projects/{projectId}/tags`, read on the review's thread so the build never waits; 404 or
  405 means none, anything else is retried like a submission and then fails the review), which the coordinator reuses before it coins one. They are model output going into a system
  prompt, so `ReviewTags.of` keeps only lowercase hyphenated labels. A field a user sets by name carries `@Setting`,
  which declares that name (and a duration's unit) once; `Settings.bind` sets it from text, and Maven reaches it only
  through `MojoSettings`, which copies every parameter whose property is a setting's name off the goal's descriptor.
  A mojo still declares the parameter, for its documentation and `<configuration>`, as a nullable wrapper with no
  `defaultValue` and no copy of its own (`MojoSettingsTest`); a default only the build knows, such as the trace
  directory under the build's output, is set on `RunArgs` before the bind. Gradle reaches the same names through
  `GradleSettings`: a `-P` property of the setting's name, else the `codiqo { }` property named after it without
  `codiqo.` in camel case (`review.timeoutMinutes` is `reviewTimeoutMinutes`), which has no default either
  (`GradleSettingsTest`). The daemon binds and validates them before the build, and they travel to the analysis worker
  as `AnalysisRequest.settings`, a name-to-text map the worker binds itself. Settings with no `RunArgs` instance at hand (the login, the loopback host, the upload batch,
  the 0-10 score scale and the rounding precision) are `RunArgs` constants. Protocol names (headers, paths, rule ids)
  stay beside the code that speaks the protocol.
- **The commit's earlier bugs are passed beside `RunArgs` too.** `PreviousFindings` fetches the bugs earlier runs of
  the commit reported (`GET /api/v1/projects/{projectId}/commits/{commitSha}/findings`) on the review's thread, and
  `LocalReviewer` takes them as `PreviousFinding`s. The fetch is best-effort: one attempt, and a failed call or credential
  leaves the review without the hint, since the review is worth running without it. A hidden-source project fetches none: the
  server keeps its paths hashed and stores no title. The triage turn shows those in a file it asks about as a hint of
  where to look again, never as evidence, and they take no verdict. The server leaves out every finding ruled a false
  positive and every reason a member wrote, which would steer the turn. The uncommitted-changes review and the
  `review` goal pass none.
- **The agents' prompts are Thymeleaf TEXT templates** (`thymeleaf/templates/opencode/*.txt`, rendered by
  `PromptTemplates`): values go in with `[(${...})]`, the assessment and convention parts are `th:if` blocks. Thymeleaf
  does not re-read an inserted value, so a convention file holding `[(...)]` stays text. The OpenCode configuration
  itself stays a Jackson tree: a JSON template would not escape a quote in a model name or a path.

## Hidden-Source Mode — Codiqo Stores No Source Code

**`codiqo.sourceHidden` (Gradle `-Pcodiqo.sourceHidden=true`) sends Codiqo's API no source code, and the commit scores
exactly as its plain submission would.** `SourceHiding` is the one transform, applied to every request model as it is sent
(`AnalysisSubmitter.submit`/`submitUncommitted`/`exclude`, `HotspotSnapshots.submit`, `ProjectHalts.halt`), after the
local review has read and labelled the plain code. Every one of those methods takes a `SourceHiding` (`NONE` for plain),
and the per-commit runs (`submit-commit-analysis`, `analyze-uncommitted-changes`, the Gradle worker) and the commit
index (`CommitIndexRun`, which stores excluded authors' exclusions) reach them only through `HttpCodiqoServer` (the
`CodiqoServer` port), which holds the run's `SourceHiding` and its one credential, so no send path of theirs can forget
it. `CodiqoAccess` makes that server for every Maven goal, Gradle task and Node command, `submit-analysis-file` included,
and is the one reader of the switch: a text that is neither true nor false, a blank one included, is refused before
anything is sent or paid for. Hand it the text as it was written and never declare the switch as a `Boolean` parameter:
Maven reads `yes`, a misspelt word and a blank as false, and such a run sent plain source. Maven also injects null for an
expression that names nothing (`${env.HIDE_SOURCE}` unset) and for an element left empty, which
`MojoSettings.sourceHidden` tells apart from a switch nobody gave, and Groovy casts null and a blank to false for a
`boolean` property, so `CodiqoExtension` keeps what the block wrote and refuses it once a Codiqo task asks. Maven makes the server in the goals' `doPrepare`; Gradle resolves the key in `GradleModelCollector`.
`CodiqoAccess.halt`, for a run that died without halting its project, needs only the switch and takes one it cannot read
for a hidden project's, so the halt is always recorded and at worst lacks its log.

- **Dropped:** file contents, unit bodies and diffs, clone slices, annotation arguments, diagnostic and finding
  messages, build, exclusion and halt detail, the review trace (never uploaded), and every text the
  review wrote (summary, rationales, reasoning, observations, bug texts and fixes, label reasons, senior-review
  reasons). The SOLID violations and architecture issues stay as hashes, since rules price them by count.
- **Reasons** (exclusion, build failure, halt) keep their general description, every file name and path masked by
  `SourceHiding.reason` (`changed files: [******.sql]`, `******.java:[10,5] cannot find symbol`); a name with spaces is
  masked back to the nearest bracket, comma or colon, words of the description included. A bare identifier a message
  quotes is not recognised. The review's tags stay: they are short labels, not code.
- **Hashed:** every identifier, HMAC-SHA256 under `codiqo.sourceHashKey` (at least 32 characters, from a CI secret;
  both plugins read `env:VAR`), which only the organization holds. The key must stay the same for the whole project: the
  server joins a unit's file with a clone's, a diagnostic's and a bug's, and a label's signature with its unit's, and
  compares a compile error's file and message (a keyed hash, unlike a diagnostic's dropped message) with the parent's.
  Nothing is normalised before hashing, so two plain values are equal exactly when their hashes are.
- **Paths** are hashed segment by segment (separators kept); the last segment keeps its extension, or its whole name
  for a config file `ConfigFiles` recognises (`pom.xml`, `*.gradle.kts`, `libs.versions.toml`): the scorer picks the
  language and the line filter from exactly those. `/dev/null` stays. Module directories are hashed segment by segment whole, as a file's directories are; the
  blob ids of git's `index` line are keyed hashes too.
- **The diff** keeps git's headers (naming the hashed paths), hunk headers, prefixes, whitespace and punctuation; every
  `MovedLineDetector.WORD_TOKEN` token becomes a keyed hash of the same kind, a literal keeps its quotes with its
  content hidden like a line (the invocation count matches call shapes inside literals; content with no token
  is hashed into private-use characters unless it holds a block comment's end), and only the words the scorer
  reads by name stay (each `FileKinds` row's words: `import` and Java's control-flow keywords). Non-ASCII runs become private-use
  characters, whitespace of any script stays, and a `$` followed by a digit stays digit-led (no new call shape). Line counts, comment and import filtering, moved lines and invocation counts are then unchanged, and the
  server can score it again.
- **Kept:** the commit's metadata and message (skip detection reads it), project and module coordinates (for Gradle the
  project's path, for an npm package its directory), dependencies, metrics, coverage, locations and the review's scores,
  gates, labels and tags.
- `SourceHidingTest.theHiddenSubmissionScoresAsThePlainOne` pins the equivalence; point
  `-Dcodiqo.hiddenSource.submissions` at a directory of `-Dcodiqo.dumpAnalysis=true` dumps to check real commits.
- **Not hidden from the model:** the local review still sends the code to the model provider, by default through
  Codiqo's proxy (`codiqo.review.baseUrl`), which passes it on and stores no body.
