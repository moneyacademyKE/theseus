(ns bb-agent.web-extras
  "Extra Web Deck API handlers for Waves 1-3 harness parity:
   - GET  /api/models?session=<id>   model catalog + per-session token/cost HUD
   - POST /api/model                 persist per-session model selection
   - GET  /api/skills                discover all loaded skills for Recipe Launcher
   - POST /api/session/fork          fork a session's turns 0..upToIndex into a new session
   - GET  /api/diff?session=<id>     bounded read-only git status + diff for session cwd"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.aci :as aci]
            [bb-agent.acp-helpers :as acp-h]
            [bb-agent.compression :as compression]
            [bb-agent.config :as config]
            [bb-agent.model :as model]
            [bb-agent.session :as session]
            [bb-agent.skill :as skill]
            [bb-agent.web-http :as http]
            [clojure.string :as str])
  (:import [java.util UUID]))

(def ^:private max-diff-chars 48000)

(defn- session-usage-totals [session-id]
  (let [turns (session/load-turns session-id)]
    (reduce (fn [acc t]
              (let [u (:usage t)
                    in-t (long (or (:input-tokens u) (:prompt-tokens u) 0))
                    out-t (long (or (:output-tokens u) (:completion-tokens u) 0))
                    tot (long (or (:total-tokens u) (+ in-t out-t)))
                    cost (double (or (:cost-usd u) 0.0))]
                (-> acc
                    (update :tokens + tot)
                    (update :cost-usd + cost))))
            {:tokens 0 :cost-usd 0.0}
            turns)))

(defn handle-models
  "GET /api/models?session=<id> — model catalog + per-session usage/context HUD."
  [req]
  (http/guarded
   req
   (fn []
     (let [sid (or (not-empty (get (http/query-params req) :session)) "web")
           cfg (config/load-config)
           eff (model/effective-config (assoc cfg :session/id sid))
           payload (acp-h/models-payload cfg sid)
           totals (session-usage-totals sid)]
       {:session sid
        :current (:currentModelId payload)
        :available (:availableModels payload)
        :contextTokens (compression/model-context-tokens (:model eff))
        :sessionTokens (:tokens totals)
        :sessionCostUsd (:cost-usd totals)}))))

(defn handle-set-model
  "POST /api/model {session, modelId} — persist per-session model selection."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [payload (http/parse-json-body req)]
       (when-not payload
         (throw (ex-info "invalid-json" {:status 400})))
       (let [sid (or (not-empty (str (:session payload))) "web")
             model-id (str/trim (str (or (:modelId payload) "")))
             cfg (config/load-config)
             [prov m] (acp-h/parse-model-id model-id)
             effective-prov (or prov (:provider cfg) :infered-local)]
         (when (str/blank? m)
           (throw (ex-info "missing modelId" {:status 400})))
         (model/save-session-model! sid effective-prov m)
         {:ok true
          :session sid
          :modelId (acp-h/model-id-str effective-prov m)})))))

(defn handle-skills
  "GET /api/skills — list all discovered skills for the Recipe Launcher."
  [req]
  (http/guarded
   req
   (fn []
     (let [skills (try (skill/discover-all-skills) (catch Exception _ []))]
       {:skills (mapv (fn [{:keys [name description]}]
                        {:name (str name)
                         :description (str (or description ""))})
                      skills)}))))

(defn handle-fork
  "POST /api/session/fork {session, upToIndex} — clone turns 0..upToIndex into a new session."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [payload (http/parse-json-body req)]
       (when-not payload
         (throw (ex-info "invalid-json" {:status 400})))
       (let [src-id (str/trim (str (or (:session payload) "")))]
         (when (str/blank? src-id)
           (throw (ex-info "missing session" {:status 400})))
         (let [turns (vec (session/load-turns src-id))
               n (count turns)
               idx (if (number? (:upToIndex payload))
                     (min (dec n) (max 0 (long (:upToIndex payload))))
                     (dec n))
               sliced (if (and (pos? n) (>= idx 0))
                        (subvec turns 0 (inc idx))
                        [])
               new-id (str "web-fork-" (subs (str (UUID/randomUUID)) 0 8))
               src-meta (session/load-metadata src-id)
               cfg (config/load-config)]
           (session/touch-metadata! new-id (cond-> cfg (:cwd src-meta) (assoc :cwd (:cwd src-meta))))
           (when (seq sliced)
             (session/save-turns! new-id sliced))
           {:sessionId new-id
            :source src-id
            :turnsCount (count sliced)}))))))

(defn- bound-str [s cap]
  (:text (aci/bounded-with-offload!
          (str (or s ""))
          cap
          {:tag "web_status"
           :label "… [truncated]"})))

(defn handle-diff
  "GET /api/diff?session=<id> — bounded read-only git status & diff for session cwd."
  [req]
  (http/guarded
   req
   (fn []
     (let [sid (or (not-empty (get (http/query-params req) :session)) "web")
           meta (session/load-metadata sid)
           cwd (let [c (:cwd meta)]
                 (if (and (string? c) (fs/directory? c)) c (System/getProperty "user.dir")))
           run-git (fn [& args]
                     (try
                       (let [res (apply p/sh {:dir cwd :out :string :err :string
                                              :continue true :timeout 5000}
                                        "git" args)]
                         (if (zero? (:exit res)) (:out res) ""))
                       (catch Exception _ "")))
           diff-res (aci/bounded-with-offload!
                     (run-git "diff")
                     max-diff-chars
                     {:session-id sid
                      :tag "web_diff"
                      :label "… [truncated]"})]
       (cond-> {:session sid
                :cwd cwd
                :status (bound-str (run-git "status" "--short") 8000)
                :diff (:text diff-res)}
         (:offload-path diff-res) (assoc :offload/path (:offload-path diff-res)))))))
