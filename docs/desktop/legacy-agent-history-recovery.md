# Recover a legacy active Desktop Agent history (offline only)

Current desktop development builds preserve older active Agent summaries, because those versions did not hold the current cross-process history lock. A free lock alone cannot prove that an older app has stopped writing its history. Consequently, closing the older instance does **not** automatically retire its active row. The current Agent refuses a new task rather than guessing whether previous actions finished.

This procedure is an explicit, local archival operation, not recovery or replay of the task. No history file is automatically deleted or reset. An archived summary may describe actions that already took effect; inspect the affected system independently.

## Before changing any file

1. Stop or finish any running Agent operation where possible. Resolve pending work independently; closing an app is not evidence that the task succeeded.
2. Fully exit **all** SilentExec desktop instances, including older versions and any SilentExec CLI instance. Use **Quit** from the desktop system tray menu, not **Hide to Tray**; merely closing or hiding the window is not proof of exit. On Windows, check Task Manager's **Details** view for remaining `silent-exec-desktop.exe`, `silent-exec-pc.exe`, and `silent-exec-cli.exe` processes, as well as any renamed or older SilentExec history writers. Do not end unrelated processes. If you cannot establish that all SilentExec history writers have stopped (including another session using the same data directory), do not proceed. Ask for help instead.
3. Do not edit history JSON, change statuses, delete lock files, or remove any other application data. Do not run this procedure concurrently with any app or CLI instance.

## Preserve the old file

1. Open your existing SilentExec configuration directory in the file manager. On Windows, the default is `%LOCALAPPDATA%\silent-exec`. On Linux, the default is `$XDG_CONFIG_HOME/silent-exec` when set; otherwise `$HOME/.config/silent-exec`. When the platform-specific environment variable is unavailable, the fallback uses `HOME`, then `USERPROFILE`, followed by `.config/silent-exec`; if neither exists, the fallback is relative to the process working directory. Do not infer a working-directory path from another process. If the expected directory is absent or you are unsure which location your application actually uses, stop rather than moving a guessed file.
2. Locate the exact regular file named `agent-task-summaries.json` in that directory. If it is missing, linked, not a regular file, or if the folder is redirected to an uncertain location, stop. Preserve it locally and privately: it may contain your task-summary information.
3. Rename only this file to a **previously unused** name such as `agent-task-summaries.legacy-2026-12-31.archive.json` in the same directory. Do not overwrite any existing archive; choose another unique name if necessary. Keep the archive intact. Do not rename/delete the persistent `agent-task-summaries.lock`, Chat history, settings, model files, or other files.
4. Verify that the renamed file exists, that the original filename is absent, and that its size (and preferably SHA-256 digest) is unchanged. If the rename fails or the original is unexpectedly recreated, stop and do not attempt repeated moves.

## Reopen the current version

Start only the current desktop version. Its active Agent summary history starts empty and a new task can be admitted. The old archive is retained but does not appear in the active history, and its IDs are separate from the new file. There is no automatic import, merge, replay, or resumption of archived tasks. Never move an archive back into the active filename while an instance is running, and do not overwrite a newer history.

If you need to retain access to older summaries, keep this private archive and request a future explicit read-only import/archive viewer rather than editing the new history. This procedure does not establish that an old task completed, that previously dispatched system actions were undone, or that all older processes can be detected automatically.
