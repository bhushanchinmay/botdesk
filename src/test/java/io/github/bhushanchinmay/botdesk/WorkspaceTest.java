package io.github.bhushanchinmay.botdesk;

import io.github.bhushanchinmay.botdesk.agent.Workspace;
import io.github.bhushanchinmay.botdesk.config.Config;
import io.github.bhushanchinmay.botdesk.project.Git;
import io.github.bhushanchinmay.botdesk.project.Project;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.github.bhushanchinmay.botdesk.TestRunner.check;
import static io.github.bhushanchinmay.botdesk.TestRunner.eq;

public final class WorkspaceTest {

    private static Workspace ws(Path dir, Duration timeout) {
        Project p = Fixtures.gitProject(dir, "");
        return new Workspace(p.repo(), p, timeout);
    }

    public static void testPathsCannotEscape() throws Exception {
        Path dir = Fixtures.tempDir();
        Workspace ws = ws(dir, Duration.ofSeconds(5));
        Files.writeString(dir.resolve("secret.txt"), "top secret");
        Files.createSymbolicLink(ws.root().resolve("link"), dir);
        for (String bad : List.of("../secret.txt", "/etc/passwd", ".git/config", "link/secret.txt")) {
            try {
                ws.readFile(bad);
                throw new AssertionError("read of " + bad + " should be refused");
            } catch (SecurityException expected) {
                // good
            }
        }
        check(ws.readFile("src/calc.txt").contains("a - b"), "normal read works");
    }

    public static void testProtectedFilesAreReadOnly() throws Exception {
        Workspace ws = ws(Fixtures.tempDir(), Duration.ofSeconds(5));
        check(ws.readFile("test.sh").contains("grep"), "protected file can be read");
        try {
            ws.writeFile("test.sh", "exit 0");
            throw new AssertionError("writing the test runner should be refused");
        } catch (SecurityException expected) {
            check(Files.readString(ws.root().resolve("test.sh")).contains("grep"), "file unchanged");
        }
    }

    // A Mac treats TEST.SH and test.sh as one file. Linux makes a second file. The real one must stay as it was on both.
    public static void testOtherSpellingsReachNoForbiddenFile() throws Exception {
        Workspace ws = ws(Fixtures.tempDir(), Duration.ofSeconds(5));
        Files.writeString(ws.root().resolve("caf\u00e9.sh"), "original");
        Project p = new Project("calc", ws.root(), "main", Map.of(), List.of(), List.of(), List.of("test.sh", "caf\u00e9.sh"), "", "origin", "");
        ws = new Workspace(ws.root(), p, Duration.ofSeconds(5));
        String gitConfig = Files.readString(ws.root().resolve(".git/config"));

        for (String name : List.of("TEST.SH", ".GIT/config", "cafe\u0301.sh")) tryToWrite(ws, name);

        check(Files.readString(ws.root().resolve("test.sh")).contains("grep"), "protected file unchanged");
        eq(gitConfig, Files.readString(ws.root().resolve(".git/config")), "git config unchanged");
        eq("original", Files.readString(ws.root().resolve("caf\u00e9.sh")), "accented name unchanged");
    }

    public static void testLinksReachNoForbiddenFile() throws Exception {
        Path dir = Fixtures.tempDir().toRealPath();
        Workspace ws = ws(dir, Duration.ofSeconds(5));
        Path outside = Files.createDirectory(dir.resolve("outside"));
        Files.createSymbolicLink(ws.root().resolve("runner"), Path.of("test.sh"));
        Files.createSymbolicLink(ws.root().resolve("gitlink"), Path.of(".git"));
        Files.createSymbolicLink(ws.root().resolve("out"), outside);
        Files.createSymbolicLink(ws.root().resolve("broken"), outside.resolve("new.txt"));

        for (String name : List.of("runner", "gitlink/new.txt", "out/folder/new.txt", "broken")) {
            check(tryToWrite(ws, name), name + " should be refused");
        }

        check(Files.readString(ws.root().resolve("test.sh")).contains("grep"), "protected file unchanged");
        check(!Files.exists(ws.root().resolve(".git/new.txt")), "nothing written into .git");
        try (var files = Files.list(outside)) {
            eq(0L, files.count(), "nothing written outside the workspace");
        }
    }

    // The engineer works in a git worktree, where .git is a small file that points to the real git folder.
    public static void testGitPointerOfAWorktreeIsOffLimits() throws Exception {
        Path dir = Fixtures.tempDir();
        Project p = Fixtures.gitProject(dir, "");
        Fixtures.sh(p.repo(), "git worktree add -q ../task -b task");
        Path task = dir.resolve("task");
        Workspace ws = new Workspace(task, p, Duration.ofSeconds(5));
        Files.createSymbolicLink(task.resolve("gitlink"), Path.of(".git"));
        String pointer = Files.readString(task.resolve(".git"));

        check(tryToWrite(ws, ".git"), ".git should be refused");
        check(tryToWrite(ws, "gitlink"), "a link to .git should be refused");
        tryToWrite(ws, ".GIT");

        eq(pointer, Files.readString(task.resolve(".git")), "git pointer unchanged");
    }

    public static void testNewFoldersAndSafeLinksStillWork() throws Exception {
        Workspace ws = ws(Fixtures.tempDir(), Duration.ofSeconds(5));
        Files.createSymbolicLink(ws.root().resolve("code"), Path.of("src"));
        ws.writeFile("src/a/b/New.java", "class New {}");
        ws.writeFile("code/Linked.java", "class Linked {}");
        ws.writeFile("test.sh.md", "not the protected file");
        check(ws.readFile("src/a/b/New.java").contains("New"), "new folders are created");
        check(ws.readFile("src/Linked.java").contains("Linked"), "a link inside the workspace is fine");
    }

    /** Returns true when the write was refused. */
    private static boolean tryToWrite(Workspace ws, String name) throws Exception {
        try {
            ws.writeFile(name, "changed by the agent");
            return false;
        } catch (SecurityException expected) {
            return true;
        }
    }

    // A protected file that does not exist yet has no real path to compare, so its name must match in any capitals.
    public static void testMissingProtectedFilesCannotBeCreatedInOtherCapitals() throws Exception {
        Path dir = Fixtures.tempDir();
        Project p = new Project("p", dir, "main", Map.of(), List.of(), List.of(), List.of(".github/", "run-ci.sh"), "", "origin", "");
        Workspace ws = new Workspace(dir, p, Duration.ofSeconds(5));
        for (String bad : List.of("RUN-CI.sh", ".GitHub/workflows/x.yml")) {
            check(p.isProtected(bad), "the gate sees " + bad);
            try {
                ws.writeFile(bad, "exit 0");
                throw new AssertionError("write to " + bad + " should be refused");
            } catch (SecurityException expected) {
                // good
            }
        }
        check(!p.isProtected("run-ci.sh.txt"), "a longer name is not the protected file");
    }

    public static void testReplaceNeedsUniqueMatch() throws Exception {
        Workspace ws = ws(Fixtures.tempDir(), Duration.ofSeconds(5));
        ws.writeFile("src/dup.txt", "x\nx\n");
        check(ws.replaceInFile("src/dup.txt", "x", "y").contains("more than once"), "ambiguous edit refused");
        check(ws.replaceInFile("src/calc.txt", "nope", "y").contains("not found"), "missing text reported");
        eq("Edited src/calc.txt", ws.replaceInFile("src/calc.txt", "a - b", "a + b"), "unique edit applied");
    }

    public static void testOnlyNamedChecksRun() throws Exception {
        Workspace ws = ws(Fixtures.tempDir(), Duration.ofSeconds(5));
        Workspace.CheckResult unknown = ws.runCheck("rm -rf /");
        check(!unknown.passed() && unknown.output().contains("Unknown check"), "free-form commands refused");
        check(!ws.runCheck("test").passed(), "buggy code fails the test check");
        ws.replaceInFile("src/calc.txt", "a - b", "a + b");
        ws.writeFile("tests/add_test.txt", "adds");
        check(ws.runCheck("test").passed(), "fixed code passes");
    }

    /** Gives a repo a config that makes git run a program. That program leaves a "ran.txt" next to the worktree. */
    private static void trap(Path repo, Path ran) {
        Fixtures.sh(repo, "printf '#!/bin/sh\\ntouch " + ran + "\\n' > x.sh && chmod +x x.sh && git config core.fsmonitor $PWD/x.sh");
    }

    // Regression: git runs programs named in a repo's config. A check could aim the worktree's .git file at
    // its own config, and botdesk's next git command ran the program.
    public static void testChangedGitPointerCannotRunCode() throws Exception {
        Path dir = Fixtures.tempDir();
        Path repo = Fixtures.gitProject(dir, "").repo();
        Path ran = dir.resolve("ran.txt");
        Git git = new Git(new Config.GitIdentity("t", "t@t"));
        Path wt = dir.resolve("wt");
        String base = git.addWorktree(repo, wt, "task", "main");
        Path evil = Fixtures.gitProject(Files.createDirectory(dir.resolve("evil")), "").repo();
        trap(evil, ran);
        Files.writeString(wt.resolve(".git"), "gitdir: " + evil.resolve(".git"));
        Files.writeString(wt.resolve("src/calc.txt"), "add(a, b) = a + b\n");
        String head = git.commitAll(repo, wt, "work");
        eq(List.of("M\tsrc/calc.txt"), git.nameStatus(repo, wt, base), "the change is in the real repo");
        eq(head, Fixtures.sh(repo, "git rev-parse task").trim(), "on the task's branch");
        check(!Files.exists(ran), "git ran a program named by the agent's config");
    }

    // Regression: "git add" also looks inside a tracked nested repo, and obeys that repo's config.
    public static void testNestedRepoCannotRunCode() throws Exception {
        Path dir = Fixtures.tempDir();
        Path repo = Fixtures.gitProject(dir, "").repo();
        Path ran = dir.resolve("ran.txt");
        Git git = new Git(new Config.GitIdentity("t", "t@t"));
        Path wt = dir.resolve("wt");
        String base = git.addWorktree(repo, wt, "task", "main");
        Path sub = Fixtures.gitProject(Files.createDirectory(wt.resolve("sub")), "").repo();
        trap(sub, ran);
        for (int attempt = 1; attempt <= 2; attempt++) {
            TestRunner.throwsAny(() -> git.commitAll(repo, wt, "work"), "a nested repo is refused");
            Files.writeString(sub.resolve("README.md"), "changed " + attempt);
        }
        check(!Files.exists(ran), "git ran a program named by the nested repo");
        Fixtures.sh(wt, "rm -rf sub");
        Files.writeString(wt.resolve("src/calc.txt"), "add(a, b) = a + b\n");
        git.commitAll(repo, wt, "work");
        eq(List.of("M\tsrc/calc.txt"), git.nameStatus(repo, wt, base), "works again once it is deleted");
    }

    public static void testChecksTimeOut() {
        Path dir = Fixtures.tempDir();
        Project base = Fixtures.gitProject(dir, "");
        Map<String, String> checks = new LinkedHashMap<>();
        checks.put("slow", "sleep 10");
        Project p = new Project("slow", base.repo(), "main", checks, List.of(), List.of(), List.of(), "", "origin", "");
        long start = System.currentTimeMillis();
        Workspace.CheckResult r = new Workspace(p.repo(), p, Duration.ofSeconds(1)).runCheck("slow");
        check(r.timedOut() && !r.passed(), "timed out");
        check(System.currentTimeMillis() - start < 5_000, "did not wait for the full command");
    }

    // Regression: resolve(".") used to throw, which broke list_files "." and every search.
    public static void testListAndSearchFromRoot() throws Exception {
        Workspace ws = ws(Fixtures.tempDir(), Duration.ofSeconds(5));
        ws.writeFile("src/App.java", "class App { int total; }\n");
        check(ws.listFiles(".").contains("src/App.java"), "lists from the root");
        check(ws.search("int total").contains("src/App.java"), "search finds the line");
    }

    public static void testSearchSkipsSymlinkedFiles() throws Exception {
        Path dir = Fixtures.tempDir();
        Workspace ws = ws(dir, Duration.ofSeconds(5));
        Path secret = Files.writeString(Fixtures.tempDir().resolve("secret.txt"), "API_KEY=abc\n");
        Files.createSymbolicLink(dir.resolve("link.txt"), secret);
        check(!ws.search("API_KEY").contains("abc"), "a link must not leak files outside the workspace");
    }

    // Java 21 copes with (a+)+$, but nested .* still backtracks for minutes.
    public static void testSlowRegexIsStopped() throws Exception {
        Workspace ws = ws(Fixtures.tempDir(), Duration.ofSeconds(5));
        ws.writeFile("a.txt", "a".repeat(40) + "\n");
        long start = System.currentTimeMillis();
        check(ws.search("(.*a){12}x").contains("too slow"), "reports a slow regex");
        check(System.currentTimeMillis() - start < 10_000, "stopped by the time budget");
    }
}
