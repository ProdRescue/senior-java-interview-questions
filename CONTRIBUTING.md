# Contributing to senior-java-interview-questions

Contributions that sharpen technical accuracy, add runnable Java 21 proofs, or improve Staff-level follow-up depth are welcome.

## Standards

1. **Java 21 target:** All code under `code/` must compile with `javac --release 21 -Xlint:all -Werror` and pass `./run-tests.sh` with zero external dependencies.
2. **Question format:** Every question must include Weak, Senior, and Staff answers plus at least two concrete interviewer follow-ups.
3. **No hand-waving:** Cite real JVM flags, JFR events, JDK classes, or profiling tools rather than vague advice.
4. **Verify before opening a PR:** Run `./run-tests.sh` locally and verify all relative Markdown links resolve.
