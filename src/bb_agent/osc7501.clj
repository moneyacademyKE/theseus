(ns bb-agent.osc7501
  "Pure encoder and TTY-gated emitter for the OSC 7501 Program Status Protocol
   (v2.25.0, ADR 0226).

   Decomplects declarative CLI agent state (`idle`, `working`, `blocked`,
   `done`, `error`, `clear`) from terminal presentation so Theseus natively
   drives tab badges, progress rings, and Activity Mode alerts in Rex,
   Ghostty, Otty, Contour, and Paneflow without polluting non-TTY pipes."
  (:require [clojure.string :as str])
  (:import (java.nio.charset StandardCharsets)
           (java.util Base64)))

(def ^:private valid-states #{:idle :working :blocked :done :error :clear})
(def ^:private valid-kinds #{:permission :question :auth})
(def ^:private max-msg-chars 160)

(defn- sanitize-token [s]
  (let [t (str/replace (str (or s "")) #"[^A-Za-z0-9._-]" "")]
    (when-not (str/blank? t) t)))

(defn- b64-utf8 [s]
  (let [clean (-> (str (or s "")) (str/replace #"\s+" " ") str/trim)
        clipped (if (> (count clean) max-msg-chars)
                  (str (subs clean 0 (dec max-msg-chars)) "…")
                  clean)]
    (when-not (str/blank? clipped)
      (.encodeToString (Base64/getEncoder) (.getBytes clipped StandardCharsets/UTF_8)))))

(defn encode
  "Pure: encode an OSC 7501 escape sequence string (`ESC ] 7501 ; ... ESC \\`)
   or nil when `:state` is invalid."
  [{:keys [state kind progress app msg] :or {app "theseus"}}]
  (let [st (when state (keyword (str/lower-case (name state))))]
    (when (contains? valid-states st)
      (let [k (when kind (keyword (str/lower-case (name kind))))
            pct (when (number? progress) (max 0 (min 100 (long (Math/round (double progress))))))
            app* (sanitize-token app)
            msg* (b64-utf8 msg)
            parts (cond-> [(str "state=" (name st))]
                    (and (= :blocked st) (contains? valid-kinds k)) (conj (str "kind=" (name k)))
                    (and (= :working st) (some? pct)) (conj (str "progress=" pct))
                    app* (conj (str "app=" app*))
                    msg* (conj (str "msg=" msg*)))]
        (str "\u001b]7501;" (str/join ":" parts) "\u001b\\")))))

(defn enabled?
  "True when OSC 7501 emission is explicitly enabled (`THESEUS_OSC7501=1`) or
   attached to an interactive console and not disabled (`THESEUS_OSC7501=0`)."
  ([] (enabled? (System/getenv "THESEUS_OSC7501") (some? (System/console))))
  ([env-val tty?]
   (let [v (some-> env-val str str/trim str/lower-case)]
     (cond
       (#{"0" "false" "off" "no"} v) false
       (#{"1" "true" "on" "yes"} v) true
       :else (boolean tty?)))))

(defn emit!
  "Emit an OSC 7501 status sequence to `writer` (default `*err*`) when `enabled?`.
   Returns the emitted sequence string, or nil when suppressed."
  ([payload] (emit! payload {}))
  ([payload {:keys [writer force?]}]
   (when (or force? (enabled?))
     (when-let [seq-str (encode payload)]
       (let [w (or writer *err*)]
         (.write ^java.io.Writer w ^String seq-str)
         (.flush ^java.io.Writer w)
         seq-str)))))
