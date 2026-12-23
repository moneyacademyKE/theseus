(ns bb-agent.preflight-outbound
  "Static census of Telegram file-send sites and their preflight guards."
  (:require [babashka.fs :as fs]
            [bb-agent.platform :as platform]
            [clojure.string :as str]))

(def outbound-endpoints
  "Telegram Bot API methods that put a FILE on the wire. sendMessage carries text
   and is deliberately out of scope for a file guard — naming that is the
   negative scope, not an omission."
  ["sendDocument" "sendPhoto"])

(def outbound-guard-marks
  "What counts as 'this file routes through the guarded door'."
  ["inspect-outbound!" "send-file!"])

(def outbound-scan-roots ["src" "scripts" "modules/social-video/src"])
(def outbound-scan-exts #{"clj" "cljc" "cljs" "bb" "sh"})
(def outbound-skip-re
  "Tests and snapshots are not live paths: a test's fake curl is a fixture, and
   yesterday's .bak is a copy."
  #"(^|/)(test|tests)/|\.bak-")

(defn- outbound-files
  [root]
  (let [base (fs/path root)]
    (->> (for [r outbound-scan-roots
               :let [d (fs/path base r)]
               :when (fs/exists? d)
               ;; "**", not "**/*": the latter requires at least one
               ;; directory level, so it silently skips every file sitting
               ;; directly in the root — which is ALL of scripts/. Measured
               ;; 2026-10-19: `**/*` over scripts/ returned [] while the
               ;; directory held two live send paths. Directories come back too
               ;; and the regular-file? test drops them.
               p (fs/glob d "**")
               :when (and (fs/regular-file? p)
                          (contains? outbound-scan-exts
                                     (some-> (fs/extension p) str/lower-case))
                          (not (re-find outbound-skip-re (platform/posix-slashes p))))]
           p)
         (map str)
         sort)))

(defn outbound-sites
  "Every Telegram FILE-send site under `root` as data: one row per LINE, so a
   second send added inside an already-guarded file is still visible (IRIS's
   'it could not count'). :guarded? is file-level and says so — a guard in the
   wrong function of a guarded file is invisible to this scan, which is stated
   rather than implied, exactly as IRIS states what its own gate cannot see."
  [root]
  (let [base (fs/path root)]
    (->> (outbound-files root)
         (mapcat
          (fn [f]
            (let [lines (str/split-lines (slurp f))
                  body (str/join "\n" lines)
                  guarded? (boolean (some #(str/includes? body %) outbound-guard-marks))]
              (for [[i line] (map-indexed vector lines)
                    :let [hits (filterv #(str/includes? line %) outbound-endpoints)]
                    :when (seq hits)]
                {:file (platform/posix-slashes (fs/relativize base (fs/path f)))
                 :line (inc i)
                 :text (str/trim line)
                 :endpoints hits
                 :guarded? guarded?}))))
         (sort-by (juxt :file :line))
         vec)))

(defn sites-report
  "Human-readable parity report. The negative scope is part of the answer."
  [rows root]
  (let [loose (filterv (complement :guarded?) rows)]
    (concat
     (map (fn [r]
            (format "%s %s:%s  %s"
                    (if (:guarded? r) "guarded  " "UNGUARDED")
                    (:file r) (:line r) (str/join "," (:endpoints r))))
          rows)
     [(format "outbound parity: %d site(s) in %d file(s) under %s of %s — %d unguarded"
              (count rows)
              (count (distinct (map :file rows)))
              (str/join "+" outbound-scan-roots)
              root
              (count loose))
      (if (empty? rows)
        "[UNVERIFIED] zero sites found — either no file leaves for Telegram from
   src/+scripts/, or outbound-endpoints / the file walk has rotted. A zero here
   is not a clean bill of health (zeph's pattern-rot rule)."
        "evidence class: a static enumeration of call sites found in text, not proof that the guard runs when a file actually leaves — a heartbeat is not enforcement, and nothing here observes a send, source honey-stack doctor.py:94. not checked: guarded-ness is FILE-level, so a guard sitting in a
   different function of a guarded file passes; sendMessage-only paths (text,
   not files) are out of scope; test/ and .bak-* are never scanned; a send built
   by string concatenation that never spells the endpoint is invisible; and a
   PASS means 'no credential pattern matched', never 'this file is safe'.")])))
