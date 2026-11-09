# NoSlop-xplatform

## Working across two machines

This repo is worked on from two machines: Kaleb's MacBook Air, and an always-on Linux laptop at home ("PaddyPantry", `~/dev`) where Claude keeps working while the Mac travels. **GitHub is the only sync channel between them.**

- **Start of a session:** run `git fetch && git status`, then `git pull --ff-only` before editing. If the pull fails (local changes, or the branches have diverged), stop and report it. Don't force-push, reset, or merge your way around it.
- **End of a piece of work:** commit and push so the other machine can pick it up. Work-in-progress goes on a branch and still gets pushed. Never leave work only on one machine.
- **Secrets:** `.env*` files are copied between machines by hand and must never be committed. If you add a new variable, update `.env.example` (create one if it's missing).
- **Big files:** raw footage, renders, datasets, build output, virtualenvs and `node_modules` stay out of git (`.gitignore`). GitHub rejects files over 100 MB, and huge pushes stall. Keep media in Drive/Dropbox and reference it.
- **Claude worktrees:** `.claude/worktrees/` is gitignored. Before ending a session in a worktree, commit and push its branch, or merge it back. Uncommitted work in a worktree exists on one machine only.
