(ns bb-agent.bloodbender
  "Thin delegation seam from `bb blood:repl` to the installed `bloodbender`
   interactive Blood REPL (`~/.local/bin/bloodbender`), preserving graceful
   fallback to `bb-agent.blood-repl` when `bloodbender` is absent or when
   legacy `BLOOD_REPL_HISTORY` / `BLOOD_REPL_SESSION` / `BLOOD_REPL_LEGACY`
   overrides are set (ADR 0317)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def bin-env-var "BLOODBENDER_BIN")

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/bloodbender"))

(defn resolve-bin
  "Precedence: (:bin opts) > $BLOODBENDER_BIN > ~/.local/bin/bloodbender > PATH."
  ([] (resolve-bin {} (System/getenv)))
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env]
   (let [non-blank (fn [s] (when (and (string? s) (not (str/blank? s))) s))]
     (or (non-blank (:bin (when (map? opts) opts)))
         (non-blank (get env bin-env-var))
         (let [d (default-bin)]
           (when (fs/executable? d) d))
         (some-> (fs/which "bloodbender") str)))))

(defn available?
  "True when a `bloodbender` executable is resolved and runnable."
  ([] (available? {} (System/getenv)))
  ([opts] (available? opts (System/getenv)))
  ([opts env]
   (boolean (when-let [b (resolve-bin opts env)]
              (fs/executable? b)))))

(defn legacy-override?
  "True when env explicitly requests the legacy built-in REPL or its
   `BLOOD_REPL_HISTORY` / `BLOOD_REPL_SESSION` contract."
  ([] (legacy-override? (System/getenv)))
  ([env]
   (let [non-blank? (fn [k] (let [v (get env k)] (and (string? v) (not (str/blank? v)))))]
     (boolean (or (non-blank? "BLOOD_REPL_LEGACY")
                  (non-blank? "BLOOD_REPL_HISTORY")
                  (non-blank? "BLOOD_REPL_SESSION"))))))

(defn delegate-argv
  "Build the `bloodbender` argv for `bb blood:repl` CLI args.
   - Empty args → interactive `[bin]`
   - Flag args (`-e`, `--version`, `--help`, `--script`, ...) → passed straight through
   - Bare expression(s) → `[bin \"-e\" (join \" \" args)]`"
  [bin args]
  (let [xs (vec (remove #{"--"} args))]
    (cond
      (empty? xs) [bin]
      (str/starts-with? (str (first xs)) "-") (into [bin] xs)
      :else [bin "-e" (str/join " " xs)])))

(defn should-delegate?
  "True when `bb blood:repl` should exec `bloodbender` instead of the built-in loop."
  ([] (should-delegate? {} (System/getenv)))
  ([opts env]
   (and (not (legacy-override? env))
        (available? opts env))))

(defn exec!
  "Run `bloodbender` with inherited stdio (preserving full TTY, SIGWINCH,
   bracketed paste, and `-isig` Ctrl-C). Returns the child exit code."
  [args]
  (let [bin (resolve-bin)
        argv (delegate-argv bin args)
        res (apply p/shell {:continue true} argv)]
    (long (or (:exit res) 0))))
