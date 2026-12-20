# The language server's import inputs stay in RunArgs

`RunArgs` carries four values that no user sets: the build tool whose importer the language server runs
(`buildTool`), the JDK and the arguments the analysed build's Gradle ran with (`gradleJavaHome`, `gradleArguments`),
and the Java agents attached to the language server (`agents`). Each plugin sets them before the run, and only the
Java language server reads them (`JdtLspClient`, `JdtLspProcess`). They stay there, although the per-run state of the
Maven fork and the analysed modules was moved out of `RunArgs` (`MavenFork`, `ModuleSet`).

## Considered Options

- **A value of their own, handed from each plugin to the language server.** The language server imports the work
  tree before the build hands over its modules (`importWorkTree` runs while the commit builds), so the values cannot
  travel with `ModuleSet`. They would have to be passed through the language-neutral registry instead:
  `LanguageSupport.analysis`, `DefaultLanguageProcessors` and `JavaLanguageSpec`, about fifteen files, for a value of
  four fields with no behaviour of its own. What a Gradle import needs and which agents a JVM takes would then sit in
  the interface every language implements. Rejected: it moves the fields without making anything deeper, and
  `RunArgs` keeps other per-run state (the repository, the commit) by design anyway.
