# BOOT.md — Theseus startup & self-maintenance

> **The canonical page is `../brain/knowledge/boot-and-self-maintenance.md`.**
> Read that; this file is the breadcrumb that gets you there, not a second copy.
> Two copies of one doctrine drift apart, and then nobody knows which is true.

Why the brain and not the repo: the doctrine is about *the agent's* startup,
memory, and service life — it is identity-adjacent, it changes with the agent
rather than with the code, and the brain is where identity lives. The repo holds
the machinery it describes.

Thirty-second version, if you are standing in the code and in a hurry:

1. `git log --oneline -5` — know what changed before you speak.
2. `bb what-changed` — what the running release actually is.
3. `bb doctor` — only if something smells wrong; boot already ran doctor-lite
   and DMs the owner when degraded.
4. Write durable things down **before** replying: preferences → `bb memory add`,
   fixes → `brain/improvements.md`, lessons → `brain/knowledge/`, reports →
   `state/reports/`.
5. There is no build step. Babashka is interpreted, so a restart *is* the deploy,
   and `brain/` is not watched by hot reload — brain edits land on the next read
   or the next restart, never "live".
