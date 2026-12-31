(ns bb-agent.tool.document-read
  "The document_read tool: read a text file under an explicit output budget.

   Extracted from bb-agent.tool.process, which had grown past the 500 LOC
   ceiling and failed the release certification's LOC gate (2026-12-31).
   The tool's behaviour is unchanged; only its address moved."
  (:require [bb-agent.tool.common :as common]
            [bb-agent.tool.path :as path]
            [bb-agent.tool.process-guards :as guards]
            [cheshire.core :as json]))

(defn document-read!
  "Read a text file, cutting it to the shared document budget with a marker
   that names the recovery command."
  [{:keys [path]}]
  (let [target (cond
                 (and (some? path) (not (string? path)))
                 (guards/invalid-string-arg "document_read" :path path)

                 :else
                 (path/checked-read-path "document_read" path))]
    (cond
      (= :error (:status target)) target

      (path/protected-secret-path? target)
      (common/error-result "document_read"
                           (str "Refused: protected secret path: " path)
                           {:path path :executed? false})

      (path/file-too-large? target common/max-read-bytes)
      (common/error-result "document_read"
                           (str "File too large: " path)
                           {:path path :max/bytes common/max-read-bytes})

      (path/binary-file? target)
      (common/error-result "document_read"
                           (str "Refused: binary file (use shell tools like file/strings/hexdump): " path)
                           {:path path :executed? false :binary? true})

      :else
      (let [text (slurp (str target))
            total (count text)
            budget common/max-doc-chars
            ;; Output budgeting: the cut is DATA, not a fact the tool keeps to
            ;; itself. Before this change document_read returned exactly
            ;; max-doc-chars of a longer file with no marker of any kind, so a
            ;; 20000-char slice of a 635358-char file was indistinguishable from
            ;; the whole file — a false-clean payload, measured 2026-11-11 on
            ;; brain/improvements.md: keys back were :path and :text, and
            ;; nothing said the read had been cut.
            ;; Shape from ruslanudintyv-ai/agent-self-learning-core,
            ;; core/commands/base.py:261 _apply_output_budgets, which appends
            ;; "... [TRUNCATED {excess} chars by Output Budget. Use specific
            ;; query/slice] ..." and sets truncated plus _budget_notice with the
            ;; real total beside what was shown.
            ;; Two decisions are ours: the marker stays INSIDE the budget, since
            ;; a notice that pushed the payload past its own ceiling would defeat
            ;; the point; and the marker names a recovery command, because a
            ;; count alone tells the reader nothing it can act on. The excess
            ;; depends on the marker's own length, so the slice is solved by
            ;; bounded fixed-point iteration and asserted at or under budget by
            ;; a test rather than trusted.
            truncated? (> total budget)
            marker (fn [excess]
                     (str "\n... [TRUNCATED " excess " of " total " chars by the"
                          " document_read budget of " budget ". Read the rest:"
                          " shell sed -n 'A,Bp' " target "] ..."))
            kept (if truncated?
                   (loop [k (max 0 (- budget (count (marker 0)))) i 0]
                     (let [k2 (max 0 (- budget (count (marker (- total k)))))]
                       (if (or (= k2 k) (>= i 8)) k2 (recur k2 (inc i)))))
                   total)
            document {:path (str target)
                      :text (if truncated?
                              (str (subs text 0 kept) (marker (- total kept)))
                              text)
                      :total-chars total
                      :shown-chars kept
                      :truncated truncated?}]
        (common/ok-result "document_read"
                          {:path (str target)
                           :stdout (json/generate-string document)
                           :stderr ""
                           :exit/code 0
                           :document document})))))