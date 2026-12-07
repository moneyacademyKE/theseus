(ns bb-agent.tool.path
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.tool.common :as common]
            [clojure.string :as str]))

;; Path tools validate structure; approval mode decides whether a call runs.
;; Protected secret paths (config, web auth records, tokens, private keys)
;; stay off-limits to read/search/export tools even under :auto-safe or :auto-all.

(defn- expand-tilde
  "Expand exact `~` or leading `~/` to user.home so file tools and path guards
   never create literal `./~/` directories or miss `~/.ssh/*` checks (ADR 0095)."
  [p]
  (let [s (str p)]
    (if (or (= s "~") (str/starts-with? s "~/"))
      (fs/expand-home s)
      (fs/path s))))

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
         [".config" "gh" "hosts.yml"]
         [".config" "gcloud" "credentials.db"]
         [".config" "gcloud" "application_default_credentials.json"]]))

(defn- user-home-shell-profile-paths [user-home]
  (set (map #(safe-canonical (fs/path user-home %))
            [".bashrc" ".zshrc" ".bash_profile" ".zprofile" ".profile" ".zshenv"])))

(def ^:private protected-roots-cache (atom {}))

(defn- protected-roots-for [home-str user-home]
  (let [k [home-str user-home]]
    (or (get @protected-roots-cache k)
        (let [entry {:exact-set (set (concat (theseus-protected-paths)
                                             (user-home-secret-paths user-home)))
                     :gnupg (safe-canonical (fs/path user-home ".gnupg"))
                     :ssh-dir (safe-canonical (fs/path user-home ".ssh"))
                     :shell-profiles (user-home-shell-profile-paths user-home)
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

(defn- path-has-adjacent-components? [canon a b]
  (let [parts (mapv str (fs/components canon))]
    (boolean
     (some (fn [[x y]] (and (= a x) (= b y)))
           (partition 2 1 parts)))))

(defn- git-control-write-path?
  "True when canonical path targets .git/config or .git/hooks/* (CVE-2026-26268 / GitSpawn)."
  [canon]
  (or (path-has-adjacent-components? canon ".git" "config")
      (path-has-adjacent-components? canon ".git" "hooks")))

(defn- hook-config-write-path?
  "True when canonical path targets project .theseus/hooks.edn or global <home>/hooks.edn."
  [canon hooks-edn]
  (or (path-has-adjacent-components? canon ".theseus" "hooks.edn")
      (= canon hooks-edn)))

(defn- recipe-config-write-path?
  "True when canonical path targets project .theseus/recipes/* or global <home>/recipes/* (ADR 0077)."
  [canon recipes-dir]
  (or (path-has-adjacent-components? canon ".theseus" "recipes")
      (fs/starts-with? canon recipes-dir)))

(defn- mcp-config-write-path?
  "True when canonical path targets agent-executed MCP server or settings configs
   (.mcp.json, .theseus/mcp.edn, <home>/mcp.edn, .cursor/mcp.json,
   .claude/settings.json, .claude/settings.local.json) (ADR 0092)."
  [canon mcp-edn]
  (or (= ".mcp.json" (str (fs/file-name canon)))
      (= canon mcp-edn)
      (path-has-adjacent-components? canon ".theseus" "mcp.edn")
      (path-has-adjacent-components? canon ".cursor" "mcp.json")
      (path-has-adjacent-components? canon ".claude" "settings.json")
      (path-has-adjacent-components? canon ".claude" "settings.local.json")))

(defn protected-write-path?
  "True when p (after symlink resolution) is a protected secret path, a
  high-impact SSH control file (~/.ssh/authorized_keys, ~/.ssh/config),
  a Git control/hook target (.git/config, .git/hooks/*), a Theseus
  deterministic hooks/recipes config, or an agent-executed MCP/settings config."
  [p]
  (when-not (str/blank? (or (some-> p str) ""))
    (let [canon (safe-canonical p)
          home-str (str (config/home))
          user-home (System/getProperty "user.home")
          {:keys [exact-set gnupg ssh-dir shell-profiles hooks-edn recipes-dir mcp-edn]}
          (protected-roots-for home-str user-home)]
      (boolean
       (or (contains? exact-set canon)
           (fs/starts-with? canon gnupg)
           (ssh-private-key-in-dir? canon ssh-dir)
           (contains? shell-profiles canon)
           (git-control-write-path? canon)
           (hook-config-write-path? canon hooks-edn)
           (recipe-config-write-path? canon recipes-dir)
           (mcp-config-write-path? canon mcp-edn)
           (and (fs/starts-with? canon ssh-dir)
                (contains? #{"authorized_keys" "config"}
                           (str (fs/file-name canon)))))))))

(defn checked-read-path [tool-name path]
  (cond
    (str/blank? (or path ""))
    (common/error-result tool-name (str tool-name " requires :path") {})

    :else
    (let [target (expand-tilde path)]
      (if (fs/exists? target)
        target
        (common/error-result tool-name (str "File not found: " path) {:path path})))))

(defn checked-write-path [tool-name path]
  (if (str/blank? (or path ""))
    (common/error-result tool-name (str tool-name " requires :path") {})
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
