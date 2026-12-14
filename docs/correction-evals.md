# Check an opted-in correction offline

Use this when an operator explicitly wants a correction about **tool choice** to become a regression check. Theseus does not discover corrections, scan chat history, call a model, execute tools from the trace, or publish a fixture. Output-only corrections aren't supported by this format.

1. Pick a baseline `.traj.edn` and a candidate `.traj.edn` from comparable runs of the same task (for example, local captures under `state/evals/trajectories/`). Keep both traces local: they can contain sensitive details.
2. Write a small EDN fixture in your own words. Use a neutral ID and name only the tools that should or shouldn't appear. Don't copy the correction, prompt, tool arguments, output, or session ID into it.

   ```clojure
   {:id "prefer-file-reader"
    :assertions {:required-tools ["read_file"]
                 :forbidden-tools ["shell"]}}
   ```

3. Run `bb eval correction fixture.edn before.traj.edn after.traj.edn`. It reads only these three files. The evaluator ignores arguments, outputs, and trace metadata. It checks the same fixture against both runs and prints only the assertion results, not the traces.
4. Review the fixture and the two outcomes before committing the fixture. `ready-for-review` (exit 0) means the baseline failed and the candidate passed. `baseline-passed` means the pair didn't reproduce the defect; `candidate-failed` means the fix didn't pass (both exit 1). Malformed input is exit 2. Re-run with the same baseline and a fresh candidate to check for a regression.

This compares recorded tool choices, not the quality of a model's reply. A good fixture catches an observable defect, not just a difference between two traces.
