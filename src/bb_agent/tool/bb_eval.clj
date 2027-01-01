(ns bb-agent.tool.bb-eval
  "`bb_eval`: run Babashka code from a temp script file.

   Why this exists: `shell {cmd: \"bb -e '...'\"}` re-parses the code through a
   shell layer, so every nested quote has to be escaped twice. Session audit
   (2026-12-08) measured 62 stderr blobs that were quoting failures, not logic
   failures. Here the code goes to a file and `bb` is invoked with that path as
   argv, so the shell never sees the code at all.

   This executes arbitrary code, so it is classified `:costly-reversible` by
   bb-agent.approval (same gate as write_file) and must be denied by any
   sandbox profile that denies `shell`."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.aci :as aci]
            [bb-agent.clj-load :as clj-load]
            [bb-agent.config :as config]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.path :as path]
            [bb-agent.tool.process :as process]
            [bb-agent.warm-eval :as warm-eval]
            [clojure.string :as str]))

(def ^:private max-output-chars 16000)
(def ^:private default-timeout-ms 60000)

(defn- arg [args k]
  (or (get args k) (get args (name k))))

(defn- bounded [s]
  (:text (aci/bounded-with-offload! s max-output-chars
                                    {:tag "bb_eval"
                                     :label "...[truncated]"
                                     :strict-cap? true})))

(defn- tmp-dir []
  (fs/path (config/home) "state" "tmp"))

(defn- resolve-dir
  "Directory the script runs in. Defaults to the data home, same as shell."
  [cwd]
  (let [raw (when (and (some? cwd) (not (str/blank? (str cwd)))) (str cwd))]
    (if raw
      (let [r (path/checked-read-path "bb_eval" raw)]
        (if (= :error (:status r)) r (str r)))
      (str (config/home)))))

(defn- cleanup! [f]
  (try (fs/delete-if-exists f)
       (catch Exception e
         (binding [*out* *err*]
           (println "[bb_eval] temp cleanup failed:" (str f) (.getMessage e)))
         nil)))

(defn run-bb-eval!
  "Write `code` to a temp .clj file and run it with `bb` (default), or execute
   in-process inside the persistent per-session SCI sandbox when `:warm true`."
  [args]
  (let [code (str (or (arg args :code) ""))
        warm? (boolean (arg args :warm))
        reset? (boolean (arg args :reset))
        timeout-ms (common/safe-timeout-ms (or (arg args :timeout-ms) default-timeout-ms))
        dir (resolve-dir (arg args :cwd))
        load-reason (clj-load/reason code)]
    (cond
      (and warm? reset? (str/blank? code))
      (common/ok-result "bb_eval" (warm-eval/reset-session! (:session/id args)))

      (str/blank? code)
      (common/error-result "bb_eval" "bb_eval requires non-blank :code" {:executed? false})

      ;; A source that PARSES but cannot LOAD is refused before it reaches a temp
      ;; file or a compiler. clj-load/reason is nil for UNPARSEABLE source, so
      ;; that verdict stays with the reader that owns it (bd-978f / bd-6473 class).
      (some? load-reason)
      (common/error-result "bb_eval"
                           (str "Clojure will not load: " load-reason)
                           {:executed? false})

      warm?
      (let [res (warm-eval/eval-warm! {:session-id (:session/id args)
                                       :code code
                                       :timeout-ms timeout-ms
                                       :reset? reset?})
            body {:stdout (bounded (:stdout res))
                  :stderr (bounded (:stderr res))
                  :value (bounded (str (or (:value res) "")))
                  :exit/code (:exit/code res)
                  :warm? true
                  :eval-count (:eval-count res)
                  :us (:us res)
                  :ms (:ms res)}]
        (if (:ok? res)
          (common/ok-result "bb_eval" body)
          (common/error-result "bb_eval" (str "warm bb_eval error: " (:error res)) body)))

      (= :error (:status dir))
      dir

      :else
      (let [started (System/nanoTime)
            file (str (fs/create-temp-file {:dir (str (fs/create-dirs (tmp-dir)))
                                            :prefix "bbeval-"
                                            :suffix ".clj"}))]
        (try
          (spit file code)
          (let [proc (p/process ["bb" file]
                                {:dir dir
                                 :in ""
                                 :out :string
                                 :err :string
                                 :continue true
                                 :env (process/sanitized-shell-env (System/getenv))})
                res (deref proc timeout-ms ::timeout)
                ms (long (/ (- (System/nanoTime) started) 1000000))]
            (if (= ::timeout res)
              (do (p/destroy-tree proc)
                  (common/error-result "bb_eval"
                                       (str "bb_eval timed out after " timeout-ms "ms")
                                       {:executed? true :ms ms :cwd dir
                                        :hint "for long work use shell {background: true}"}))
              (let [body {:stdout (bounded (str (:out res)))
                          :stderr (bounded (str (:err res)))
                          :exit/code (:exit res)
                          :ms ms
                          :cwd dir}]
                (if (zero? (:exit res))
                  (common/ok-result "bb_eval" body)
                  (let [err-line (->> (str/split-lines (str (:err res)))
                                      (map str/trim)
                                      (remove #(or (str/blank? %)
                                                   (str/starts-with? % "-----")
                                                   (str/starts-with? % "Type:")))
                                      first)
                        msg (if err-line
                              (str "bb_eval exited " (:exit res) ": "
                                   (subs err-line 0 (min 160 (count err-line))))
                              (str "bb_eval exited " (:exit res)))]
                    (common/error-result "bb_eval" msg body))))))
          (catch Exception e
            (common/error-result "bb_eval"
                                 (or (ex-message e) (.getName (class e)))
                                 {:executed? false :cwd dir}))
          (finally
            (cleanup! file)))))))

(def handlers
  {"bb_eval" run-bb-eval!})
