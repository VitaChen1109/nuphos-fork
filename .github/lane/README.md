# Android lane

Runs the Android checks a contributor makes before opening a pull request on standard GitHub-hosted runners: the new tests fail on the base, unit tests, lint compared with the base, builds, the related device tests, and an end-to-end flow of the real app against a real backend.

It is started by hand (`workflow_dispatch`) for one item, and nothing is retried. **Everything here is public**: the commits, this directory, the logs, the artifacts and the pictures. Use fictional data only.

```sh
gh workflow run android-lane.yml --ref lane/android -f item=<item>
```

## An item

`items/<item>/item.json`; test and class names may leave out `ai.nuphos.android.`:

| Field | Meaning |
| --- | --- |
| `base`, `head` | Full SHAs. The base is an ancestor of the head. |
| `prove.files` | Test files taken from the head and added to the base. |
| `prove.patch` | Optional file of the item: a stand-in for a type the base does not have, which behaves as the base does. |
| `prove.unit`, `prove.device` | `fail` and `pass`: `Class#test` names. On the base exactly these run, exactly `fail` fail, each on an assertion. On the head all pass. |
| `related` | Device test classes to run on the head. The classes of `prove.device` are always added. |
| `skipped` | `Class#test` names that skip themselves. Any other skip is a failure. |
| `shards` | 1 to 6 runners for `related`; 4 when left out. |
| `e2e` | Left out: the run says NOT RUN and does not pass. Otherwise as below, with the files in `items/<item>/e2e/`. |

| `e2e` field | Meaning |
| --- | --- |
| `stack` | Script put in `scripts/e2e` and run there with Bun. It starts the real stack with `startStack()`, writes `ready.json` (with `port`) to `$E2E_ARTIFACTS`, and answers `ask-<name>` until `done` appears. |
| `flow` | Bash script for the booted emulator. It sources `$LANE/flow.sh` and names each phase. |
| `copy` | Other files and the directory each goes to, such as the device test that drives the app. |
| `phases` | Every phase the flow has to record, in order. |
| `asks` | Questions for the stack and the seconds to wait. The answer needs `"asMeant": true`. |
| `pictures` | PNG files the run has to leave. Look at them: nothing checks what they show. |

`items/8789` is a complete example. `items/check-wrong-names` has a test and a class that do not exist and no E2E: it has to fail.

## Reading a run

The Verdict job lists each check as passed, FAILED or NOT RUN, and passes only when all of them ran and passed. The app itself lists the related tests before they run, so a test that is missing, or an emulator that goes away, is a failure.

"Report on the emulator process" says how the emulator ended, with memory and disk until then. A core dump holds the process's memory: only the function names on its stacks are printed, and the dump is deleted on the runner.
