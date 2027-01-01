(ns bb-agent.plan-verify
  "Verification-command execution for Plan Engine v2.

   Split out of `bb-agent.plan` so the command ceiling has ONE named home and
   `plan.clj` stays under its 500-LOC ceiling.

   Why the ceiling is overridable: the honest whole-plan gate is often the real
   suite (`bb test:bb-agent`, ~4 minutes) or a slow build. A hardcoded 30s made
   every such plan unarchivable. Precedence is plan field -> dynamic binding ->
   default, and the timeout error names the limit it actually hit."
  (:refer-clojure :exclude [run!])
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.config :as config]
            [bb-agent.platform :as platform]
            [clojure.string :as str]))

(def default-verify-timeout-ms
  "Ten minutes: comfortably above a real 4-minute suite, so 'timed out' means
   hung, not merely slow."
  600000)

(def ^:dynamic *verify-timeout-ms*
  "Dynamic override of the verification ceiling. Bind it in tests or one-off
   runs instead of patching call sites."
  default-verify-timeout-ms)

(defn timeout-ms
  "Resolve the ceiling for `plan` (nil-tolerant). The plan field wins over the
   dynamic binding, which wins over the default."
  [plan]
  (max 1 (long (or (:verify-timeout-ms plan)
                   *verify-timeout-ms*
                   default-verify-timeout-ms))))

(defn run!
  "Run verification shell command `cmd` in `cwd`. Returns
   {:ok? bool :exit n :stdout s :stderr s}, or a timeout/exception failure.
   A timed-out command is killed with its whole tree and the error names the
   ceiling it hit."
  ([cmd cwd] (run! cmd cwd *verify-timeout-ms*))
  ([cmd cwd limit-ms]
   (let [dir (if (and (string? cwd) (fs/directory? cwd)) cwd (str (config/home)))
         limit (max 1 (long (or limit-ms *verify-timeout-ms* default-verify-timeout-ms)))]
     (try
       (let [proc (p/process (platform/bash-argv cmd)
                             {:dir dir :out :string :err :string :continue true})
             res (deref proc limit ::timeout)]
         (if (= ::timeout res)
           (do (p/destroy-tree proc)
               {:ok? false :exit -1 :timed-out? true :timeout-ms limit
                :error (str "verification command timed out (" limit "ms)")})
           {:ok? (zero? (:exit res))
            :exit (:exit res)
            :stdout (:out res)
            :stderr (:err res)}))
       (catch Exception e
         {:ok? false :exit -1 :error (or (ex-message e) (.getName (class e)))})))))

(defn failure-detail
  "Why a verification run failed, as one string. Includes the timeout reason
   (which names the ceiling it hit), so a caller's message is never
   `(exit -1): ` with nothing after the colon."
  [v]
  (str/trim (str (:error v) " " (:stderr v) " " (:stdout v))))

(defn run-for-plan
  "Run `cmd` at the ceiling recorded on `plan`."
  [cmd cwd plan]
  (run! cmd cwd (timeout-ms plan)))
