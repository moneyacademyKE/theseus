#!/usr/bin/env bb
(ns tiktok-watch
  "Thin entrypoint for the hourly TikTok creator watch schedule.
   Delegates to bb-agent.tiktok-watch inside the pinned social-video module."
  (:require [bb-agent.telegram-social-video]))

(defn tick! [opts]
  ((requiring-resolve 'bb-agent.tiktok-watch/tick!) opts))

(defn -main [& args]
  (apply (requiring-resolve 'bb-agent.tiktok-watch/-main) args))

(when (= (System/getProperty "babashka.file") *file*)
  (apply -main *command-line-args*))
