package io.github.bhushanchinmay.botdesk;

import io.github.bhushanchinmay.botdesk.agent.Workspace;
import io.github.bhushanchinmay.botdesk.config.Config;
import io.github.bhushanchinmay.botdesk.project.Git;
import io.github.bhushanchinmay.botdesk.project.Project;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.github.bhushanchinmay.botdesk.TestRunner.check;
import static io.github.bhushanchinmay.botdesk.TestRunner.eq;
import static io.github.bhushanchinmay.botdesk.TestRunner.throwsAny;

/** Runs hostile checks in real containers. Needs Docker, so it only runs with BOTDESK_DOCKER_TESTS=1. */
public final class ContainerCheckTest {

    private static final String IMAGE = "bash:5.2";
    private static final Git GIT = new Git(new Config.GitIdentity("t", "t@t"));

    /** A real task worktree. It lives under out/, because Docker on a Mac usually shares only the home folder. */
    private static Path worktree() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("out").toAbsolutePath(), "container-test").toRealPath();
        Project p = Fixtures.gitProject(dir, "");
        GIT.addWorktree(p.repo(), dir.resolve("wt"), "task", "main");
        return dir.resolve("wt");
    }

    private static Workspace.CheckResult run(Path wt, String image, int seconds, String command) {
        Project p = new Project("p", wt, "main", Map.of("c", command), List.of(), List.of(), List.of(), "", "origin", image);
        return new Workspace(wt, p, Duration.ofSeconds(seconds)).runCheck("c");
    }

    private static void refused(Path wt, String what, String command) {
        Workspace.CheckResult r = run(wt, IMAGE, 60, command);
        check(!r.passed() && !r.timedOut(), what + " should fail: " + r);
    }

    public static void testNormalChecksWork() throws Exception {
        Path wt = worktree();
        Workspace.CheckResult r = run(wt, IMAGE, 60, "grep -q 'a - b' src/calc.txt && echo made > made.txt && echo \"home $HOME\"");
        check(r.passed(), "passes: " + r);
        eq("home /tmp\n", r.output(), "output is captured");
        eq(Files.getOwner(wt), Files.getOwner(wt.resolve("made.txt")), "files belong to the same user");
        eq(3, run(wt, IMAGE, 60, "exit 3").exitCode(), "exit code is kept");
    }

    public static void testCheckSeesOnlyTheWorktree() throws Exception {
        Path wt = worktree();
        Path outside = Files.writeString(wt.resolveSibling("secret.txt"), "private");
        refused(wt, "reading a file outside", "cat " + outside);
        Files.createSymbolicLink(wt.resolve("link"), outside);
        refused(wt, "reading it through a link", "cat link");
        // This variable is set for the tests themselves. The model API keys reach botdesk the same way.
        refused(wt, "reading botdesk's environment", "test -n \"$BOTDESK_DOCKER_TESTS\"");
        // Only a header line: there is no route to any network.
        eq("1", run(wt, IMAGE, 60, "wc -l < /proc/net/route").output().strip(), "no network route");
        refused(wt, "being root", "test $(id -u) = 0");
    }

    public static void testNothingKeepsRunning() throws Exception {
        Path wt = worktree();
        check(run(wt, IMAGE, 60, "(sleep 2; touch late.txt) >/dev/null 2>&1 &").passed(), "check itself passes");
        Workspace.CheckResult slow = run(wt, IMAGE, 3, "touch started.txt; sleep 6; touch late.txt");
        check(slow.timedOut() && !slow.passed(), "timed out");
        check(Files.exists(wt.resolve("started.txt")), "the container had started");
        Thread.sleep(5_000);
        check(!Files.exists(wt.resolve("late.txt")), "nothing ran on after the check ended");
    }

    // botdesk runs git in the worktree after a check. Git runs programs named in a repo's config, so a check
    // that controls that config could run code outside the container.
    public static void testCheckCannotMakeGitRunItsCode() throws Exception {
        Path wt = worktree();
        String pointer = Files.readString(wt.resolve(".git"));
        refused(wt, "changing .git", "echo 'gitdir: evil' > .git");
        refused(wt, "deleting .git", "rm -f .git");
        refused(wt, "moving .git", "mv .git old");
        eq(pointer, Files.readString(wt.resolve(".git")), "pointer is unchanged");
    }

    public static void testDockerProblemIsNotAFailedCheck() throws Exception {
        Path wt = worktree();
        throwsAny(() -> run(wt, "Not A Valid Image", 60, "true"), "a Docker error stops the task");
    }
}
