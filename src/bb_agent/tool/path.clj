(ns bb-agent.tool.path
  (:require [bb-agent.recovered-failure :as recovered]
            [babashka.fs :as fs]
            [bb-agent.canonical-roots :as roots-ctx]
            [bb-agent.config :as config]
            [bb-agent.tool.common :as common]
            [clojure.string :as str]))

;; Path tools validate structure; approval mode decides whether a call runs.
;; Protected secret paths (config, web auth records, tokens, private keys)
;; stay off-limits to read/search/export tools even under :auto-safe or :auto-all.

(defn- expand-tilde
  "Expand exact `~`, leading `~/`, or Windows `~\\` to user.home so file tools
   and path guards never create literal `./~/` directories or miss `~/.ssh/*`
   checks (ADR 0095)."
  [p]
  (let [s (str p)]
    (cond
      (= s "~") (fs/expand-home s)
      (str/starts-with? s "~/") (fs/expand-home s)
      (str/starts-with? s "~\\") (fs/expand-home (str "~/" (subs s 2)))
      :else (fs/path s))))

(defn- safe-canonical
  "Resolve symlinks for p when possible, including dangling symlinks (via
  fs/read-link with bounded hop count) and non-existent intermediate
  directories (walking up to the nearest existing ancestor)."
  ([p] (safe-canonical p 0))
  ([p depth]
   (let [target (expand-tilde p)]
     (cond
       (>= depth 16)
       (fs/absolutize target)

       (fs/exists? target)
       (fs/canonicalize target)

       (fs/sym-link? target)
       (let [link-target (fs/read-link target)
             resolved (if (.isAbsolute link-target)
                        link-target
                        (.normalize (.resolve (fs/parent (fs/absolutize target)) link-target)))]
         (recur resolved (inc depth)))

       :else
       (loop [cur (fs/absolutize target)
              tail ()]
         (cond
           (nil? cur)
           (fs/absolutize target)

           (fs/exists? cur)
           (apply fs/path (fs/canonicalize cur) tail)

           :else
           (recur (fs/parent cur) (cons (fs/file-name cur) tail))))))))

(defn- theseus-protected-paths []
  (let [home (config/home)]
    (mapv #(safe-canonical (apply fs/path home %))
          [["config.edn"]
           ["config.last-good.edn"]
           [".web-pass.edn"]
           [".web-pass-ro.edn"]
           ["state" "web-sessions.edn"]
           ["state" "a2a-token"]
           ["state" "a2a-opencrabs-token"]])))

(defn- user-home-secret-paths [user-home]
  (mapv #(safe-canonical (apply fs/path user-home %))
        [[".aws" "credentials"]
         [".netrc"]
         [".kube" "config"]
         [".docker" "config.json"]
         [".npmrc"]
         [".pypirc"]
         [".git-credentials"]
         [".config" "gh" "hosts.yml"]
         [".config" "gcloud" "credentials.db"]
         [".config" "gcloud" "application_default_credentials.json"]]))

(defn- user-home-write-protected-paths [user-home]
  (set (concat
        (map #(safe-canonical (fs/path user-home %))
             [".bashrc" ".zshrc" ".bash_profile" ".zprofile" ".profile" ".zshenv" ".gitconfig"])
        [(safe-canonical (fs/path user-home "Documents" "WindowsPowerShell" "Microsoft.PowerShell_profile.ps1"))
         (safe-canonical (fs/path user-home "Documents" "PowerShell" "Microsoft.PowerShell_profile.ps1"))])))

(defonce ^:private protected-roots-cache (atom {}))

(defn- protected-roots-for [home-str user-home]
  (let [k [home-str user-home]]
    (or (get @protected-roots-cache k)
        (let [entry {:exact-set (set (concat (theseus-protected-paths)
                                             (user-home-secret-paths user-home)))
                     :gnupg (safe-canonical (fs/path user-home ".gnupg"))
                     :ssh-dir (safe-canonical (fs/path user-home ".ssh"))
                     :launch-agents (safe-canonical (fs/path user-home "Library" "LaunchAgents"))
                     :win-startup (safe-canonical (fs/path user-home "AppData" "Roaming" "Microsoft" "Windows" "Start Menu" "Programs" "Startup"))
                     :home-write-protected (user-home-write-protected-paths user-home)
                     :hooks-edn (safe-canonical (fs/path home-str "hooks.edn"))
                     :recipes-dir (safe-canonical (fs/path home-str "recipes"))
                     :mcp-edn (safe-canonical (fs/path home-str "mcp.edn"))}]
          (swap! protected-roots-cache
                 (fn [m]
                   (assoc (if (>= (count m) 64) {} m) k entry)))
          entry))))

(defn- ssh-private-key-in-dir? [canon ssh-dir]
  (when (fs/starts-with? canon ssh-dir)
    (let [fname (str (fs/file-name canon))]
      (and (not (str/ends-with? fname ".pub"))
           (not (contains? #{"known_hosts" "known_hosts.old" "authorized_keys" "config"}
                           fname))
           (or (str/starts-with? fname "id_")
               (boolean (re-matches #".*\.(pem|key)$" (str/lower-case fname)))
               (boolean (re-find #"_(rsa|ed25519|ecdsa|dsa)$" fname)))))))

(defn protected-secret-path?
  "True when p (after symlink resolution) points to a Theseus secret/auth file
  or a standard user credential/private-key file."
  [p]
  (when-not (str/blank? (or (some-> p str) ""))
    (let [canon (safe-canonical p)
          home-str (str (config/home))
          user-home (System/getProperty "user.home")
          {:keys [exact-set gnupg ssh-dir]} (protected-roots-for home-str user-home)]
      (boolean
       (or (contains? exact-set canon)
           (fs/starts-with? canon gnupg)
           (ssh-private-key-in-dir? canon ssh-dir))))))

(defn subtree-may-contain-secrets?
  "True when canonical `base` could contain or lie inside any protected secret
   root (`exact-set`, `~/.gnupg`, `~/.ssh`). When false, directory walkers can
   safely skip per-file `realpath` syscalls for non-symlink regular files while
   still checking symlinks via `protected-secret-path?` (ADR 0109)."
  [base]
  (if (str/blank? (or (some-> base str) ""))
    true
    (let [canon (safe-canonical base)
          home-str (str (config/home))
          user-home (System/getProperty "user.home")
          {:keys [exact-set gnupg ssh-dir]} (protected-roots-for home-str user-home)]
      (boolean
       (or (fs/starts-with? canon gnupg)
           (fs/starts-with? gnupg canon)
           (fs/starts-with? canon ssh-dir)
           (fs/starts-with? ssh-dir canon)
           (some #(fs/starts-with? % canon) exact-set))))))

(def ^:private protected-adjacent-write-pairs
  "Adjacent [parent child] path-component pairs that are always write-protected:
   Git control/hooks (CVE-2026-26268), Theseus hooks/recipes/MCP, and IDE/agent
   auto-exec configs (.cursor/mcp.json, .claude/settings*.json, .vscode/*)."
  #{[".git" "config"]
    [".git" "hooks"]
    [".theseus" "hooks.edn"]
    [".theseus" "recipes"]
    [".theseus" "mcp.edn"]
    [".cursor" "mcp.json"]
    [".claude" "settings.json"]
    [".claude" "settings.local.json"]
    [".codex" "config.toml"]
    [".gemini" "settings.json"]
    [".vscode" "tasks.json"]
    [".vscode" "mcp.json"]
    [".vscode" "settings.json"]})

(defn- norm-cmp
  "Normalize path strings case-insensitively on all OSes so case-variant writes
   (.MCP.JSON, .CLAUDE/Settings.json) are blocked uniformly — including Linux
   hosts mounting case-insensitive filesystems (ext4 casefold, SMB, vfat, Docker)."
  [s]
  (str/lower-case (str s)))

(defn- has-protected-adjacent-pair? [canon]
  (let [parts (mapv #(norm-cmp (str %)) (fs/components canon))]
    (boolean (some protected-adjacent-write-pairs (partition 2 1 parts)))))

(defn protected-write-path?
  "True when p (after symlink resolution) is a protected secret path, a
  high-impact SSH/macOS/shell/git control file (~/.ssh/{authorized_keys,config},
  ~/Library/LaunchAgents/*, ~/.bashrc..~/.zshenv, ~/.gitconfig), a Git
  control/hook target (.git/config, .git/hooks/*), a Theseus hooks/recipes
  config, or an agent/IDE auto-exec config (.mcp.json, .vscode/{tasks,mcp,settings}.json,
  .cursor/mcp.json, .claude/settings*.json)."
  [p]
  (when-not (str/blank? (or (some-> p str) ""))
    (let [canon (safe-canonical p)
          home-str (str (config/home))
          user-home (System/getProperty "user.home")
          {:keys [exact-set gnupg ssh-dir launch-agents win-startup home-write-protected
                  hooks-edn recipes-dir mcp-edn]}
          (protected-roots-for home-str user-home)
          fname (norm-cmp (str (fs/file-name canon)))
          canon-n (norm-cmp canon)
          in-set? (fn [s] (some #(= canon-n (norm-cmp %)) s))]
      (boolean
       (or (in-set? exact-set)
           (fs/starts-with? canon gnupg)
           (ssh-private-key-in-dir? canon ssh-dir)
           (in-set? home-write-protected)
           (fs/starts-with? canon launch-agents)
           (fs/starts-with? canon win-startup)
           (= canon-n (norm-cmp hooks-edn))
           (= canon-n (norm-cmp mcp-edn))
           (= ".mcp.json" fname)
           (fs/starts-with? canon recipes-dir)
           (has-protected-adjacent-pair? canon)
           (and (fs/starts-with? canon ssh-dir)
                (contains? #{"authorized_keys" "config"} fname)))))))

(defn not-found-error
  "A miss that carries the answer.

   Session audit (2026-12-08): 34 calls went to paths that differed from the
   real one by a directory level or by data-home-vs-checkout. A bare 'File not
   found' costs a whole round-trip; naming the nearest existing candidates ends
   the search in the same call."
  [tool-name path]
  (let [candidates (try (roots-ctx/nearest-candidates path)
                        (catch Exception e (recovered/report! :bb-agent.tool.path/not-found-error e)))
        roots-line (try
                     (let [{:keys [repo-root data-home brain]} (roots-ctx/roots (System/getProperty "user.dir"))]
                       (str " | roots: repo " repo-root
                            " | data " data-home
                            " | brain " brain))
                     (catch Exception _ nil))]
    (common/error-result tool-name
                         (str "File not found: " path
                              (if (seq candidates)
                                (str ". Did you mean: " (str/join " | " candidates))
                                "")
                              roots-line)
                         (cond-> {:path path}
                           (seq candidates) (assoc :candidates candidates)))))

(defn- normalize-read-candidates
  "Generate safe normalized path candidates for read tools when the verbatim
   path does not exist: strips accidental backticks/quotes, trailing `:LINE`
   suffixes from grep/stacktrace copy-paste, and (for read_file only)
   unambiguous Clojure `-` <-> `_` basename swaps (ADR 0260)."
  [tool-name raw-path]
  (let [s (str/trim (str raw-path))
        unwrapped (-> s
                      (str/replace #"^[`\"']+|[`\"']+$" "")
                      (str/replace #"^file://" ""))
        no-line (str/replace unwrapped #":\d+(?:-\d+)?$" "")
        base-cands (distinct (remove #(or (str/blank? %) (= % raw-path)) [unwrapped no-line]))
        swap-cands (when (= "read_file" tool-name)
                     (for [p (cons s base-cands)
                           :let [pth (expand-tilde p)
                                 fname (some-> (fs/file-name pth) str)
                                 parent (fs/parent pth)]
                           :when (and fname (or (str/includes? fname "-") (str/includes? fname "_")))]
                       (let [swapped (if (str/includes? fname "-")
                                       (str/replace fname "-" "_")
                                       (str/replace fname "_" "-"))]
                         (if parent (str (fs/path parent swapped)) swapped))))]
    (distinct (concat base-cands swap-cands))))

(defn- missing-path-hint
  "Shape hint at the door: a blank `:path` usually means a batched `:files`
   entry omitted `:path` or the caller used the wrong edit shape. Name the
   working form so the next call is not guess-and-check."
  [tool-name]
  (if (= "edit_file" tool-name)
    (str " — pass `:path` on the call, or on every entry of `:files` "
         "(e.g. `edit-many [{:path p :old a :new b}]` / "
         "`t/edit-file {:path p :old a :new b}`).")
    (str " — pass `:path` on the call (inside `run_workflow` use "
         "`t/read-file` / `t/write-file` / `edit-many` with `:path` on every entry).")))

(defn checked-read-path [tool-name path]
  (cond
    (str/blank? (or path ""))
    (common/error-result tool-name
                         (str tool-name " requires :path" (missing-path-hint tool-name))
                         {})

    :else
    (let [target (expand-tilde path)]
      (if (fs/exists? target)
        target
        (if-let [resolved (some (fn [c]
                                  (let [p (expand-tilde c)]
                                    (when (fs/exists? p) p)))
                                (normalize-read-candidates tool-name path))]
          resolved
          (not-found-error tool-name path))))))

(defn checked-write-path [tool-name path]
  (if (str/blank? (or path ""))
    (common/error-result tool-name
                         (str tool-name " requires :path" (missing-path-hint tool-name))
                         {})
    (expand-tilde path)))

(defn file-too-large? [path max-bytes]
  (> (fs/size path) max-bytes))

(defn binary-file?
  "Check first 512 bytes for a NUL byte so binary blobs are refused or skipped
   uniformly across read_file, edit_file, document_read, and search (ADR 0076)."
  [file]
  (try
    (with-open [is (java.io.FileInputStream. (fs/file file))]
      (let [buf (byte-array 512)
            n (.read is buf)]
        (boolean
         (and (pos? n)
              (some #(zero? (aget buf %)) (range n))))))
    (catch Exception _ true)))
