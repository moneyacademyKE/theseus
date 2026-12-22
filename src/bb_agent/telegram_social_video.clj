(ns bb-agent.telegram-social-video
  "Compatibility entrypoint. Implementation ships outside the Theseus binary."
  (:require [bb-agent.social-video-module :as module]))

(module/load-namespace! 'bb-agent.telegram-social-video)
