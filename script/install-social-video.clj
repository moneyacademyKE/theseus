#!/usr/bin/env bb
(require '[babashka.fs :as fs]
         '[babashka.process :as proc]
         '[clojure.edn :as edn])

(let [repo (fs/parent (fs/parent (fs/absolutize *file*)))
      source (fs/path repo "modules/social-video")
      home (or (System/getenv "THESEUS_HOME") (str (fs/path (System/getProperty "user.home") "theseus")))
      base (fs/path home "modules/social-video")
      manifest (edn/read-string (slurp (str (fs/path source "module.edn"))))
      id (str (System/currentTimeMillis) "-" (java.util.UUID/randomUUID))
      release (fs/path base "releases" id)
      current (fs/path base "current")
      next-link (fs/path base (str ".next-" id))]
  (when-not (and (= :social-video (:module manifest)) (= 1 (:api-version manifest)))
    (throw (ex-info "Unsupported social-video module manifest" {:manifest manifest})))
  (fs/create-dirs (fs/parent release))
  (try
    (fs/copy-tree source release)
    ;; Verify the staged source in a fresh process without using live state.
    (fs/with-temp-dir [test-home {:prefix "theseus-social-video-verify-"}]
      (let [check (proc/shell {:dir (str repo) :continue true
                               :extra-env {"THESEUS_SOCIAL_VIDEO_DIR" (str release)
                                           "THESEUS_HOME" (str test-home)
                                           "HOME" (str test-home)
                                           "USERPROFILE" (str test-home)}}
                              "bb" "social-video:test")]
        (when-not (zero? (:exit check))
          (throw (ex-info "Module verification failed" {:exit (:exit check)})))))
    (fs/create-sym-link next-link release)
    (fs/move next-link current {:atomic-move true :replace-existing true})
    (println (pr-str {:status :installed :release (str release) :previous-processes :unchanged
                      :next-step "Restart Theseus Telegram to activate; no binary rebuild required."}))
    (catch Exception e
      (fs/delete-if-exists next-link)
      (when-not (= (str release) (when (fs/exists? current) (str (fs/real-path current))))
        (fs/delete-tree release))
      (throw e))))
