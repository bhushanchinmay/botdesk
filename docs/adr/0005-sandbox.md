# 5. Worktree per task, named checks only

Status: accepted; checks can run in containers since the last update below

**Context.** Agents edit code and must prove it works, without access to anything else.

**Decision.** Each task gets its own git worktree on its own branch. Agent paths are confined to it.
The only commands are the checks named in the project file; there is no shell tool and no network tool.
Test runners and CI files are read-only.

**Consequences.** A small, auditable attack surface. Agents cannot install tools or explore with ad-hoc commands.
Checks still run code the agent wrote, as the botdesk OS user. Next: one container per check, `--network none`.

## Update after code review

A review found three gaps in the first version. Each now has a test in `WorkspaceTest`.

- `resolve(".")` checked the root's parent for links and always failed, so `list_files "."` and `search` never
  worked with a real model. The scripted model in the tests never asked for ".", which is why it slipped through.
- `search` read every file it listed without going through `resolve()`, so a symlink inside the repo could leak a
  file from outside it. Search now resolves each path and skips links.
- The model chooses the search regex. A pattern like `(.*a){12}x` backtracks for minutes. Search now wraps each line
  in a `CharSequence` that throws after a 3 second deadline. Small and dependency-free; a non-backtracking engine
  (RE2/J) would be the stronger fix if we ever accept a library.


## Update: names are not files

The path rules compared the text of a path. The file system decides which file a name means, and one file can have
many names: other capitals on a Mac, another Unicode form, or a link. Seven of nine tried routes got past the rules,
and two of them wrote outside the worktree. In a task worktree `.git` is a small
pointer file, and `.GIT` let the agent rewrite it. Every rule now compares real paths. For a new file, that is the real path
of its nearest existing folder plus the rest.

A protected file that does not exist yet has no real path to compare. On a Mac, an agent could create `RUN-CI.sh` where
`run-ci.sh` was protected but missing. So protected names now also ignore capitals. The cost: on Linux, where those are
two different files, both are refused. Other Unicode forms of a missing name are still not caught.

Still open: a check could swap a folder for a link between the comparison and the write. One container per check is
the answer to that too.

## Update: one container per check

Checks run code the agent wrote. Before this change, all six things I tried from inside a check worked: read a file
outside, write one, read a model API key, use the network, leave a program running, and make botdesk's own `git` run code.

A project can now set `checkImage`. Each check then gets a new container with no network, no extra rights and no
environment from botdesk. Only the worktree is shared. Three details matter more than the container itself:

- **botdesk's git never reads the worktree's `.git` file.** botdesk runs `git` after a check, and git runs programs that a
  repo's config names. A check that aims `.git` at its own config could run code outside the container that way. A
  read-only mount was my first answer. It locks one name, and on a Mac `.GIT` went straight past it. So `Git` now takes
  the location from the attached repo, which no container can see. The mount stays as a second lock.
- **A nested repo is refused.** `git add` looks inside a tracked repo and obeys its config too, even with a container, so
  `Git.commitAll` stops before git gets there.
- **A timeout removes the container by name.** Killing the `docker` command leaves its container running.

Docker's own failures (exit 125) stop the task and ask you. The agent cannot repair Docker, so asking it wastes money.

Optional, not the default: an image has to hold the project's tools and dependencies, and botdesk cannot guess that.
The cost is that a project without `checkImage` is barely safer than before: the two git routes above are closed, but its checks can still do anything your user can.
