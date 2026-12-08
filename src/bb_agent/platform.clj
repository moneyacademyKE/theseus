(ns bb-agent.platform
  "Cross-platform OS, path, shell, and filesystem primitives for Windows & POSIX.

   Centralizes OS detection, forward-slash path normalization, Windows shell
   discovery (Git Bash / PowerShell / cmd), detached process spawning, and
   Windows-safe tree deletion (clearing read-only attributes on .git/objects)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File]
           [java.lang ProcessBuilder ProcessBuilder$Redirect]
           [java.net URI]
           [java.nio.file FileSystems Files LinkOption]))

(def windows?
  (str/includes? (str/lower-case (or (System/getProperty "os.name") "")) "win"))

(def macos?
  (str/includes? (str/lower-case (or (System/getProperty "os.name") "")) "mac"))

(def posix?
  (not windows?))

(def null-device
  (if windows? "NUL" "/dev/null"))

(defn posix-slashes
  "Convert any Windows backslashes in path `p` to forward slashes for
   cross-platform matching, globs, and canonical display."
  [p]
  (when (some? p)
    (str/replace (str p) "\\" "/")))

(defn home-dir
  "Resolve the user's home directory across POSIX (HOME) and Windows (USERPROFILE)."
  []
  (or (not-empty (System/getenv "HOME"))
      (not-empty (System/getenv "USERPROFILE"))
      (System/getProperty "user.home")))

(defn windows-abs-path?
  "True when `s` starts with a Windows drive-letter path (e.g. C:/ or C:\\) or UNC path."
  [s]
  (let [p (str (or s ""))]
    (boolean (or (re-find #"^[A-Za-z]:[/\\]" p)
                 (str/starts-with? p "\\\\")))))

(defn absolute-path-str?
  "True when `s` is an absolute path on either POSIX (/...) or Windows (C:/..., C:\\..., \\\\...)."
  [s]
  (let [p (str (or s ""))]
    (or (str/starts-with? p "/")
        (windows-abs-path? p))))

(defn file-uri->path
  "Parse a `file://` URI into a java.nio.file.Path, tolerating Windows paths
   such as `file://C:\\Users\\...` and `file:///C:/Users/...`."
  [uri]
  (when (and (string? uri) (str/starts-with? uri "file://"))
    (let [parsed (try
                   (fs/path (URI. uri))
                   (catch Exception _e false))]
      (if parsed
        parsed
        (let [fallback (try
                         (let [raw (subs uri (count "file://"))
                               norm (str/replace raw "\\" "/")]
                           (cond
                             ;; file:///C:/... -> C:/...
                             (re-find #"^/[A-Za-z]:/" norm) (fs/path (subs norm 1))
                             ;; file://C:/... -> C:/...
                             (re-find #"^[A-Za-z]:/" norm) (fs/path norm)
                             :else (fs/path norm)))
                         (catch Exception _e false))]
          (when fallback fallback))))))

;; ---------------------------------------------------------- shell discovery

(defn- existing-exe [candidates]
  (->> candidates
       (keep identity)
       (map str)
       (filter #(and (not (str/blank? %)) (fs/regular-file? %)))
       first))

(defn- git-install-roots
  "Locate Git for Windows root directories from git.exe on PATH and standard install dirs."
  []
  (let [from-which (when-let [g (some-> (fs/which "git") fs/canonicalize)]
                     ;; e.g. C:\Program Files\Git\cmd\git.exe -> C:\Program Files\Git
                     (some-> g fs/parent fs/parent str))
        pf (System/getenv "ProgramFiles")
        pf86 (System/getenv "ProgramFiles(x86)")
        local-app (System/getenv "LOCALAPPDATA")
        user-prof (System/getenv "USERPROFILE")]
    (->> [from-which
          (when pf (str (fs/path pf "Git")))
          (when pf86 (str (fs/path pf86 "Git")))
          (when local-app (str (fs/path local-app "Programs" "Git")))
          (when user-prof (str (fs/path user-prof "scoop" "apps" "git" "current")))
          "C:\\Program Files\\Git"]
         (keep identity)
         distinct)))

(def ^:private cached-git-sh
  (delay
    (when windows?
      (or (some-> (fs/which "sh") str)
          (existing-exe
           (mapcat (fn [root]
                     [(fs/path root "bin" "sh.exe")
                      (fs/path root "usr" "bin" "sh.exe")])
                   (git-install-roots)))))))

(def ^:private cached-git-bash
  (delay
    (when windows?
      (or (some-> (fs/which "bash") str)
          (existing-exe
           (mapcat (fn [root]
                     [(fs/path root "bin" "bash.exe")
                      (fs/path root "usr" "bin" "bash.exe")])
                   (git-install-roots)))))))

(def ^:private cached-powershell
  (delay
    (when windows?
      (or (some-> (fs/which "pwsh") str)
          (some-> (fs/which "powershell") str)
          (existing-exe ["C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe"])))))

(defn find-posix-shell
  "Return path to a POSIX `sh` executable, or nil if unavailable."
  []
  (if windows?
    @cached-git-sh
    (or (some-> (fs/which "sh") str) "/bin/sh")))

(defn find-bash
  "Return path to a `bash` executable, or nil if unavailable."
  []
  (if windows?
    @cached-git-bash
    (or (some-> (fs/which "bash") str) "/bin/bash")))

(defn find-powershell
  "Return path to `pwsh` or `powershell.exe` on Windows, or nil."
  []
  @cached-powershell)

(defn shell-argv
  "Build the OS-appropriate argv vector to execute shell command string `cmd`.
   On Windows:
   - Honors THESEUS_SHELL (powershell, pwsh, cmd, bash, sh, or explicit exe path).
   - Otherwise prefers Git for Windows `sh.exe` when installed so POSIX commands
     work seamlessly, falling back to PowerShell (`-NoProfile -NonInteractive -Command`)
     or `cmd.exe /c`."
  [cmd]
  (let [s (str (or cmd ""))]
    (if-not windows?
      ["sh" "-c" s]
      (let [override (some-> (System/getenv "THESEUS_SHELL") str/trim not-empty)
            low (some-> override str/lower-case)]
        (cond
          (#{"powershell" "pwsh"} low)
          [(or (find-powershell) "powershell.exe") "-NoProfile" "-NonInteractive" "-Command" s]

          (#{"cmd" "cmd.exe"} low)
          [(or (System/getenv "COMSPEC") "cmd.exe") "/c" s]

          (#{"bash" "sh"} low)
          [(or (find-bash) (find-posix-shell) low) "-c" s]

          override
          [override "-c" s]

          :else
          (if-let [sh (or (find-posix-shell) (find-bash))]
            [sh "-c" s]
            (if-let [ps (find-powershell)]
              [ps "-NoProfile" "-NonInteractive" "-Command" s]
              [(or (System/getenv "COMSPEC") "cmd.exe") "/c" s])))))))

(defn bash-argv
  "Build argv vector to execute a bash script string `cmd`."
  [cmd]
  (let [s (str (or cmd ""))]
    (if-not windows?
      ["bash" "-c" s]
      (if-let [bash (or (find-bash) (find-posix-shell))]
        [bash "-c" s]
        (shell-argv s)))))

(def ^:private cached-bb-exe
  (delay
    (when windows?
      (let [cur (try (.orElse (.command (.info (java.lang.ProcessHandle/current))) nil)
                     (catch Exception _e false))]
        (when (and (string? cur)
                   (str/ends-with? (str/lower-case cur) "bb.exe")
                   (fs/regular-file? cur))
          cur)))))

(defn current-bb-exe
  "On Windows, return the real native `bb.exe` path (bypassing `.cmd` shims
   that mangle quotes in `bb -e` expressions), or nil."
  []
  @cached-bb-exe)

(defn ensure-bb-exe-on-path
  "On Windows, prepend the native `bb.exe` directory to PATH in `env-map` so
   child shells running `bb -e ...` hit `bb.exe` directly instead of `bb.cmd`."
  [env-map]
  (if-let [exe (current-bb-exe)]
    (let [bb-dir (str (fs/parent exe))
          path-k (or (first (filter #(= "PATH" (str/upper-case (str %))) (keys env-map)))
                     "PATH")
          cur (get env-map path-k "")]
      (if (str/includes? (str/lower-case cur) (str/lower-case bb-dir))
        env-map
        (assoc env-map path-k (if (str/blank? cur) bb-dir (str bb-dir File/pathSeparator cur)))))
    env-map))

(defn resolve-cmd-vec
  "Resolve a command vector so `[\"sh\" \"-c\" ...]`, `[\"bash\" \"-c\" ...]`,
   or `[\"bb\" ...]` works cleanly on Windows without `.cmd` quote mangling."
  [cmd-vec]
  (let [v (vec cmd-vec)
        prog (first v)]
    (if (and windows? (string? prog))
      (case prog
        "sh" (if (and (= "-c" (second v)) (= 3 (count v)))
               (shell-argv (nth v 2))
               (if-let [sh (or (find-posix-shell) (find-bash))]
                 (assoc v 0 sh)
                 v))
        "bash" (if (and (= "-c" (second v)) (= 3 (count v)))
                 (bash-argv (nth v 2))
                 (if-let [bash (or (find-bash) (find-posix-shell))]
                   (assoc v 0 bash)
                   v))
        "bb" (if-let [exe (current-bb-exe)]
               (assoc v 0 exe)
               v)
        v)
      v)))

(defn spawn-detached!
  "Spawn a background command detached from stdio pipes, appending stdout/stderr
   to `log-path`, and return the child PID string immediately."
  [dir cmd log-path]
  (if-not windows?
    (let [res (p/shell {:dir dir :out :string :err :string :continue true}
                       "bash" "-c" (str "nohup " cmd " >> " log-path " 2>&1 & echo $!"))]
      (if (zero? (:exit res))
        (str/trim (:out res))
        (throw (ex-info (str "spawn failed: " (:err res)) {:exit (:exit res)}))))
    (let [argv (bash-argv cmd)
          log-file (let [f (io/file (str log-path))]
                     (if (.isAbsolute f) f (io/file (str dir) (str log-path))))
          _ (when-let [parent (.getParentFile log-file)]
              (.mkdirs parent))
          pb (doto (ProcessBuilder. ^java.util.List argv)
               (.directory (io/file (str dir)))
               (.redirectInput (ProcessBuilder$Redirect/from (File. "NUL")))
               (.redirectErrorStream true)
               (.redirectOutput (ProcessBuilder$Redirect/appendTo log-file)))
          _ (when-let [exe (current-bb-exe)]
              (let [env (.environment pb)
                    bb-dir (str (fs/parent exe))
                    path-k (or (first (filter #(= "PATH" (str/upper-case (str %))) (keys env)))
                               "PATH")
                    cur (or (.get env path-k) "")]
                (when-not (str/includes? (str/lower-case cur) (str/lower-case bb-dir))
                  (.put env path-k (if (str/blank? cur) bb-dir (str bb-dir File/pathSeparator cur))))))
          proc (.start pb)]
      (str (.pid proc)))))

;; ----------------------------------------------------- filesystem utilities

(def ^:private cached-posix-perms?
  (delay
    (try
      (boolean (.contains (.supportedFileAttributeViews (FileSystems/getDefault)) "posix"))
      (catch Exception _ false))))

(defn posix-perms-supported?
  "True when the default filesystem supports POSIX permission attributes."
  []
  @cached-posix-perms?)

(def ^:private cached-symlinks?
  (delay
    (if-not windows?
      true
      (let [tmp (fs/create-temp-dir {:prefix "theseus-symprobe-"})]
        (try
          (let [target (fs/path tmp "t")
                link (fs/path tmp "l")]
            (spit (str target) "ok")
            (fs/create-sym-link link target)
            true)
          (catch Exception _ false)
          (finally
            (try (fs/delete-tree tmp) (catch Exception _e false))))))))

(defn symlinks-supported?
  "True when the current process can create symbolic links (always true on POSIX;
   on Windows requires Developer Mode or elevated privileges)."
  []
  @cached-symlinks?)

(defn- clear-readonly! [p]
  (try
    (Files/setAttribute p "dos:readonly" false (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
    (catch Exception _e
      (try (.setWritable (fs/file p) true) (catch Exception _e2 false)))))

(defn delete-tree-safe!
  "Recursively delete `path`, clearing Windows read-only attributes (such as
   `.git/objects/*` packs/loose objects) and retrying brief handle releases."
  [path]
  (when (and path (fs/exists? path {:nofollow-links true}))
    (if-not windows?
      (fs/delete-tree path)
      (do
        (try
          (fs/walk-file-tree
           (fs/path path)
           {:pre-visit-dir (fn [d _] (clear-readonly! d) :continue)
            :visit-file (fn [f _] (clear-readonly! f) :continue)
            :visit-file-failed (fn [_ _] :continue)})
          (catch Exception _e false))
        (loop [attempt 0]
          (let [err (try
                      (fs/delete-tree path)
                      nil
                      (catch Exception e e))]
            (when err
              (if (< attempt 4)
                (do (Thread/sleep (* 25 (inc attempt)))
                    (recur (inc attempt)))
                (throw err)))))))))

(defn pid-alive?
  "True when OS process `pid` is currently alive (Java 9+ ProcessHandle,
   cross-platform without shelling out to `kill -0`)."
  [pid]
  (try
    (let [n (cond
              (integer? pid) (long pid)
              (string? pid) (parse-long (str/trim pid))
              :else nil)]
      (if (and n (pos? n))
        (let [opt (java.lang.ProcessHandle/of n)]
          (and (.isPresent opt) (.isAlive ^java.lang.ProcessHandle (.get opt))))
        false))
    (catch Exception _ false)))

(defn terminate-pid!
  "Best-effort termination of OS process `pid` (and its descendants) using
   ProcessHandle (cross-platform without shelling out to `kill`)."
  [pid]
  (try
    (let [n (cond
              (integer? pid) (long pid)
              (string? pid) (parse-long (str/trim pid))
              :else nil)]
      (when (and n (pos? n))
        (let [opt (java.lang.ProcessHandle/of n)]
          (when (.isPresent opt)
            (let [^java.lang.ProcessHandle ph (.get opt)]
              (doseq [^java.lang.ProcessHandle child (iterator-seq (.iterator (.descendants ph)))]
                (try (.destroy child) (catch Exception _e false)))
              (.destroy ph)
              (try (.get (.onExit ph) 500 java.util.concurrent.TimeUnit/MILLISECONDS)
                   (catch Exception _e
                     (try (.destroyForcibly ph)
                          (.get (.onExit ph) 200 java.util.concurrent.TimeUnit/MILLISECONDS)
                          (catch Exception _e2 false))))
              (not (.isAlive ph)))))))
    (catch Exception _ false)))

(defn shell-runtime-info
  "Diagnostic summary of OS and discovered shell binaries for `bb doctor`."
  []
  {:os (System/getProperty "os.name")
   :arch (System/getProperty "os.arch")
   :windows? windows?
   :posix-shell (find-posix-shell)
   :bash (find-bash)
   :powershell (find-powershell)
   :posix-perms? (posix-perms-supported?)
   :symlinks? (symlinks-supported?)})
