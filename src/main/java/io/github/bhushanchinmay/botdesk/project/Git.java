package io.github.bhushanchinmay.botdesk.project;

import io.github.bhushanchinmay.botdesk.config.Config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Thin wrapper over the git command line. Each task gets its own worktree: a separate folder
 * on its own branch that shares the repo's history. Tasks never touch the main checkout or
 * each other, and nothing here ever writes to the base branch.
 *
 * <p>Commands on a worktree also take its repo, and never read the worktree's own ".git" file. A check can
 * change that file, and git runs programs named in the config it points to.
 */
public final class Git {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);

    private final Config.GitIdentity identity;

    public Git(Config.GitIdentity identity) { this.identity = identity; }

    /** Creates branch + worktree from the base branch. Returns the base commit SHA. */
    public String addWorktree(Path repo, Path worktree, String branch, String baseBranch) {
        String base = run(repo, "rev-parse", baseBranch).trim();
        run(repo, "worktree", "add", "-b", branch, worktree.toString(), base);
        return base;
    }

    public void removeWorktree(Path repo, Path worktree) {
        if (Files.exists(worktree)) runAllowFail(repo, "worktree", "remove", "--force", worktree.toString());
        runAllowFail(repo, "worktree", "prune");
    }

    /** Commits every change in the worktree. Returns the new HEAD SHA, or the old HEAD if nothing changed. */
    public String commitAll(Path repo, Path worktree, String message) {
        refuseNestedRepos(repo, worktree); // one that was already tracked, such as a submodule
        inWorktree(repo, worktree, "add", "-A");
        refuseNestedRepos(repo, worktree); // one this add just picked up
        boolean nothingStaged = runAllowFail(worktree, at(repo, worktree, "diff", "--cached", "--quiet")).exitCode == 0;
        if (!nothingStaged) inWorktree(repo, worktree, "commit", "-q", "-m", message);
        return head(repo, worktree);
    }

    /**
     * git looks inside a tracked nested repo on every later "add", and runs programs its config names.
     * A check could create one to run code as botdesk, so stop before git gets that far.
     */
    private void refuseNestedRepos(Path repo, Path worktree) {
        for (String entry : inWorktree(repo, worktree, "ls-files", "--stage", "-z").split("\0")) {
            String path = entry.substring(entry.indexOf('\t') + 1);
            if (entry.startsWith("160000 ") && Files.exists(worktree.resolve(path).resolve(".git"))) {
                throw new IllegalStateException("There is a git repo inside the worktree: " + path + ". Delete it, then retry.");
            }
        }
    }

    public String head(Path repo, Path worktree) { return inWorktree(repo, worktree, "rev-parse", "HEAD").trim(); }

    public String diff(Path repo, Path worktree, String base) { return inWorktree(repo, worktree, "diff", base + "..HEAD"); }

    /** Lines like "M\tsrc/Cart.java" or "D\ttests/CartTest.java". A rename is a D plus an A, so the gates see both names. */
    public List<String> nameStatus(Path repo, Path worktree, String base) {
        String out = inWorktree(repo, worktree, "diff", "--name-status", "--no-renames", base + "..HEAD").trim();
        return out.isEmpty() ? List.of() : Arrays.asList(out.split("\n"));
    }

    public void push(Path repo, Path worktree, String remote, String branch) {
        inWorktree(repo, worktree, "push", "-u", remote, branch);
    }

    private String inWorktree(Path repo, Path worktree, String... args) { return run(worktree, at(repo, worktree, args)); }

    /** Tells git where the worktree's data is, taken from the repo. */
    private String[] at(Path repo, Path worktree, String... args) {
        List<String> all = new ArrayList<>(List.of("--git-dir=" + gitDir(repo, worktree), "--work-tree=" + worktree.toAbsolutePath()));
        all.addAll(List.of(args));
        return all.toArray(String[]::new);
    }

    /** The repo keeps one folder per worktree. Its "gitdir" file says which worktree it belongs to. */
    private Path gitDir(Path repo, Path worktree) {
        Path all = repo.resolve(run(repo, "rev-parse", "--git-common-dir").trim()).resolve("worktrees");
        try (Stream<Path> dirs = Files.list(all)) {
            Path real = worktree.toRealPath();
            for (Path dir : dirs.toList()) {
                Path owner = dir.resolve(Files.readString(dir.resolve("gitdir")).trim()).normalize().getParent();
                if (Files.exists(owner) && owner.toRealPath().equals(real)) return dir.toRealPath();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        throw new IllegalStateException(worktree + " is not a worktree of " + repo);
    }

    // ---------- process plumbing ----------

    private record Outcome(int exitCode, String output) {}

    private String run(Path dir, String... args) {
        Outcome o = exec(dir, args);
        if (o.exitCode != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " failed: " + o.output.trim());
        }
        return o.output;
    }

    private Outcome runAllowFail(Path dir, String... args) { return exec(dir, args); }

    private Outcome exec(Path dir, String... args) {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "core.hooksPath=/dev/null"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("GIT_AUTHOR_NAME", identity.name());
        env.put("GIT_AUTHOR_EMAIL", identity.email());
        env.put("GIT_COMMITTER_NAME", identity.name());
        env.put("GIT_COMMITTER_EMAIL", identity.email());
        env.put("GIT_TERMINAL_PROMPT", "0");
        // Send output to a file, not a pipe: reading a pipe first would block until git exits,
        // so the timeout below could never fire (for example a push stuck on the network).
        Path log = null;
        try {
            log = Files.createTempFile("botdesk-git", ".log");
            pb.redirectOutput(log.toFile());
            Process p = pb.start();
            if (!p.waitFor(TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return new Outcome(-1, "git timed out after " + TIMEOUT.toSeconds() + "s");
            }
            return new Outcome(p.exitValue(), Files.readString(log, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return new Outcome(-1, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Outcome(-1, "interrupted");
        } finally {
            if (log != null) {
                try {
                    Files.deleteIfExists(log);
                } catch (IOException ignored) {
                    // temp file; the OS cleans it up
                }
            }
        }
    }
}
