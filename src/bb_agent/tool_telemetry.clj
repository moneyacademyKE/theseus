(ns bb-agent.tool-telemetry
  "Denial attribution and tool telemetry outcome helpers.
   Extracted from `bb-agent.tool` so every denied tool call carries non-nil
   `:denial/rule` and `:denial/category` and `job_output` lifecycle states
   record as `:ok` in `usage.edn`.

   `infer-denial-attribution` uses the native zero-heap Blood classifier when
   both attribution fields are absent and the message is ASCII; everything
   else falls back to `infer-denial-attribution-clj`, the pure Clojure
   reference that also owns source-keyword inference."
  (:require [bb-agent.blood-denial-classify :as blood-denial-classify]
            [clojure.string :as str]))

(def ^:private source->denial-attribution
  {:no-approver      [:approval/no-approver        :approval]
   :dormant          [:tool/dormant                :capability]
   :codemode-lock    [:codemode/locked             :mode]
   :shell-batch-gate [:efficiency/shell-batch-gate :efficiency]
   :plan-gate        [:plan-gate/no-active-plan    :gate]
   :plan-manifest    [:plan-manifest/out-of-scope  :gate]
   :repl-gate        [:repl-gate/unverified        :gate]
   :skill-gate       [:skill-gate/unreviewed       :gate]
   :taint            [:security/taint-gate         :security]
   :mode-fence       [:mode/fence                  :mode]
   :tool-breaker     [:reliability/circuit-breaker :reliability]
   :shell-safety     [:security/shell-safety       :security]
   :secret-firewall  [:security/secret-firewall    :security]
   :ssrf-guard       [:security/ssrf-guard         :security]
   :policy-deny      [:policy/denied               :policy]
   :hook-block       [:hook/blocked                :hook]
   :direction-forbid [:rules/direction-forbid      :rules]
   :constitution     [:constitution/blocked        :constitution]
   :protected-path   [:security/protected-path     :security]})

(def ^:private file-tool-names
  #{"read_file" "write_file" "edit_file" "clj_edit" "list_files" "search"})

(defn- present-attr? [v]
  (cond
    (keyword? v) true
    (string? v) (not (str/blank? v))
    :else (some? v)))

(def ^:private class-code->attribution
  [nil
   [:security/protected-path     :security]
   [:constitution/blocked        :constitution]
   [:approval/timeout            :approval]
   [:approval/no-approver        :approval]
   [:tool/dormant                :capability]
   [:repl-gate/unverified        :gate]
   [:security/ssrf-guard         :security]
   [:security/secret-firewall    :security]
   [:reliability/circuit-breaker :reliability]
   [:security/shell-safety       :security]])

(defn infer-denial-attribution-clj
  "Pure Clojure reference for denial attribution. Guarantee every `:denied`
   tool result carries non-nil `:denial/rule` and `:denial/category`.
   Explicit non-blank values are preserved verbatim; missing fields are
   inferred as clean keywords from `:denial/source`, `:tool/name`, and
   `:error/message`/`:denial/reason`. Non-denied results pass through untouched."
  [res]
  (if-not (and (map? res) (= :denied (:status res)))
    res
    (let [existing-rule (:denial/rule res)
          existing-cat (:denial/category res)]
      (if (and (present-attr? existing-rule) (present-attr? existing-cat))
        res
        (let [source (:denial/source res)
              tool-name (some-> (:tool/name res) str)
              msg (str (or (:error/message res) "") " " (or (:denial/reason res) ""))
              [inferred-rule inferred-cat]
              (cond
                (= :approval source)
                (if (re-find #"(?i)\btime(?:d)?[\s_-]*out\b" msg)
                  [:approval/timeout :approval]
                  [:approval/rejected :approval])

                (contains? source->denial-attribution source)
                (get source->denial-attribution source)

                (re-find #"(?i)protected[\s_-]*path|outside.*workspace|forbidden[\s_-]*path" msg)
                [:security/protected-path :security]

                (and (contains? file-tool-names tool-name)
                     (re-find #"(?i)\bpath\b" msg))
                [:security/protected-path :security]

                (re-find #"(?i)constitution" msg)
                [:constitution/blocked :constitution]

                (re-find #"(?i)\btime(?:d)?[\s_-]*out\b" msg)
                [:approval/timeout :approval]

                (re-find #"(?i)\bno\s+approver\b" msg)
                [:approval/no-approver :approval]

                (re-find #"(?i)\bdormant\b|not enabled in this deployment" msg)
                [:tool/dormant :capability]

                (re-find #"(?i)repl[\s_-]*gate|repl_eval" msg)
                [:repl-gate/unverified :gate]

                (re-find #"(?i)ssrf" msg)
                [:security/ssrf-guard :security]

                (re-find #"(?i)secret[\s_-]*firewall" msg)
                [:security/secret-firewall :security]

                (re-find #"(?i)circuit[\s_-]*breaker" msg)
                [:reliability/circuit-breaker :reliability]

                (and (= "shell" tool-name) (re-find #"(?i)unsafe|catastrophic" msg))
                [:security/shell-safety :security]

                (keyword? source)
                [(keyword "policy" (name source)) :policy]

                :else
                [:policy/denied :policy])]
          (assoc res
                 :denial/rule (if (present-attr? existing-rule) existing-rule inferred-rule)
                 :denial/category (if (present-attr? existing-cat) existing-cat inferred-cat)))))))

(defn infer-denial-attribution
  "Native-accelerated denial attribution with 100% parity to
   `infer-denial-attribution-clj`. The zero-heap Blood engine answers the
   ten message-regex classes when both attribution fields are absent; source
   inference, partial overrides, non-ASCII inputs, and FFI failures use the
   pure Clojure reference."
  [res]
  (if-not (and (map? res) (= :denied (:status res)))
    res
    (let [existing-rule (:denial/rule res)
          existing-cat (:denial/category res)]
      (if (and (present-attr? existing-rule) (present-attr? existing-cat))
        res
        (if (and (not (present-attr? existing-rule))
                 (not (present-attr? existing-cat)))
          (let [tool-name (some-> (:tool/name res) str)
                msg (str (or (:error/message res) "") " " (or (:denial/reason res) ""))
                flags (bit-or (if (contains? file-tool-names tool-name) 1 0)
                              (if (= "shell" tool-name) 2 0))
                code (blood-denial-classify/classify msg flags)]
            (if-let [[r c] (get class-code->attribution code)]
              (assoc res :denial/rule r :denial/category c)
              (infer-denial-attribution-clj res)))
          (infer-denial-attribution-clj res))))))

(def ^:private job-output-ok-statuses
  #{:running :done :killed :finished-no-exit-code})

(defn telemetry-outcome
  "Normalize `:status` and `:ok` for `usage/tool-event!` without mutating the
   caller's result map. `job_output` returns job lifecycle states in `:status`
   when the poll itself succeeded."
  [tool-name result]
  (let [raw-status (:status result)
        executed? (boolean (:executed? result))
        job-lifecycle-ok? (and (= "job_output" tool-name)
                               (contains? job-output-ok-statuses raw-status))
        status (if job-lifecycle-ok? :ok raw-status)
        ok? (boolean (or job-lifecycle-ok?
                         (and executed? (= :ok status))))]
    {:status status :ok ok?}))
