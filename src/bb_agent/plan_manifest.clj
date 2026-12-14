(ns bb-agent.plan-manifest
  "Pure helpers for Plan Engine v2 capability manifests (`:may-touch`) and
   stuck-phase failure history (`:fail-history`, ADR 0143)."
  (:require [babashka.fs :as fs]
            [bb-agent.hooks :as hooks]
            [clojure.string :as str]))

(defn- canonicalize-best [p]
  (let [p-abs (.normalize (fs/absolutize p))]
    (loop [cur p-abs tail []]
      (cond
        (nil? cur) p-abs
        (fs/exists? cur) (reduce (fn [acc seg] (.resolve acc (str seg)))
                                 (fs/canonicalize cur)
                                 (reverse tail))
        :else (recur (fs/parent cur) (conj tail (fs/file-name cur)))))))

(defn check-may-touch
  "Check whether writing `target-path` under `workspace` is allowed by `plan`'s
   `:may-touch` capability manifest globs."
  [plan target-path workspace]
  (let [globs (when (and (map? plan) (= :active (:status plan))) (:may-touch plan))]
    (if-not (seq globs)
      {:allowed? true}
      (let [ws-p (when (and workspace (not (str/blank? (str workspace))))
                   (try (canonicalize-best workspace) (catch Exception _ (fs/absolutize workspace))))
            t-raw (fs/path (str target-path))
            t-abs (if (.isAbsolute t-raw)
                    (.normalize t-raw)
                    (if ws-p (.normalize (.resolve ws-p t-raw)) (.normalize (fs/absolutize t-raw))))
            t-canon (try (canonicalize-best t-abs) (catch Exception _ t-abs))
            rel (if (and ws-p (fs/starts-with? t-canon ws-p))
                  (str/replace (str (fs/relativize ws-p t-canon)) #"\\" "/")
                  (str/replace (str target-path) #"\\" "/"))]
        (if (some #(boolean (re-matches (hooks/glob->regex %) rel)) globs)
          {:allowed? true :path rel}
          {:allowed? false
           :path rel
           :may-touch globs
           :reason (str "Plan capability manifest (:may-touch) forbids writing `" rel
                        "` — allowed globs: " (str/join ", " globs))})))))

(defn append-fail-history
  "Append a bounded failure record (max 5 kept) to a plan step's `:fail-history`."
  [existing fail-count verify-cmd verify-res]
  (let [raw-msg (str/trim (str (:stderr verify-res) " " (:stdout verify-res)))
        summary (subs raw-msg 0 (min 240 (count raw-msg)))]
    (vec (take-last 5 (conj (vec existing)
                            {:attempt fail-count
                             :cmd verify-cmd
                             :exit (:exit verify-res)
                             :summary summary
                             :at (System/currentTimeMillis)})))))

(defn format-fail-history
  "Render compact prior-failure summary for `plan-state-block`."
  [fail-history]
  (when (seq fail-history)
    (str "\n   prior failures: "
         (str/join "; "
                   (map (fn [{:keys [attempt exit summary]}]
                          (str "#" attempt " (exit " exit "): " summary))
                        fail-history)))))
