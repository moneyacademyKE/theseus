(ns bb-agent.shell-lexer
  "Linear-time shell lexer safety floor: distinguishes quoted/heredoc data from
   executed commands, normalizes unquoted ~/$HOME to \\uE000 and runtime
   expansions to \\uE001, tracks redirection targets, and fails closed
   (:synced? false) on unclosed quotes or excessive nesting."
  (:require [bb-agent.shell-subcmd :as subcmd]
            [clojure.string :as str]))

(def ^:private home-marker "\uE000")
(def ^:private dynamic-marker "\uE001")
(def ^:private max-nesting 40)

(defn- find-heredoc-delim
  "Find an unquoted `<<DELIM` / `<<-DELIM` / `<<'DELIM'` / `<<\"DELIM\"` opener on
   `line`, ignoring `<<<` here-strings, bit-shifts, and `<<` inside quoted strings."
  [line]
  (let [n (count line)]
    (loop [i 0 mode :normal]
      (when (< i n)
        (let [ch (.charAt ^String line i)]
          (case mode
            :single (recur (inc i) (if (= ch \') :normal :single))
            :double (cond
                      (= ch \\) (recur (+ i 2) :double)
                      (= ch \") (recur (inc i) :normal)
                      :else (recur (inc i) :double))
            :normal (cond
                      (= ch \\) (recur (+ i 2) :normal)
                      (= ch \') (recur (inc i) :single)
                      (= ch \") (recur (inc i) :double)
                      (and (= ch \<) (< (inc i) n) (= \< (.charAt ^String line (inc i))))
                      (if (and (< (+ i 2) n) (= \< (.charAt ^String line (+ i 2))))
                        (recur (+ i 3) :normal)
                        (or (second (re-find #"^<<-?\s*['\"]?([A-Za-z_][A-Za-z0-9_]*)['\"]?" (subs line i)))
                            (recur (+ i 2) :normal)))
                      :else (recur (inc i) :normal))))))))

(defn- strip-heredocs
  "Remove heredoc bodies (`<<EOF ... EOF` or `<<'EOF' ... EOF`) so literal data
   inside heredocs is never misread as executable shell commands. Ignores bash
   here-strings (`<<<`), bit-shifts (`1 << 4`), and `<<` inside quoted strings."
  [s]
  (let [lines (str/split-lines (str (or s "")))]
    (loop [in (seq lines) out [] delim nil]
      (if-let [line (first in)]
        (if delim
          (if (= (str/trim line) delim)
            (recur (next in) out nil)
            (recur (next in) out delim))
          (if-let [d (find-heredoc-delim line)]
            (recur (next in) (conj out line) d)
            (recur (next in) (conj out line) nil)))
        {:text (str/join "\n" out)
         :synced? (nil? delim)}))))

(defn- flush-tok [^StringBuilder tok tok-quoted?]
  (if (pos? (.length tok))
    (let [s (.toString tok)
          norm (if (and (not tok-quoted?)
                        (or (= s "~") (str/starts-with? s "~/")))
                 (str home-marker (subs s 1))
                 s)]
      [norm true])
    [nil false]))

(defn- append-flushed [tok tok-quoted? cur-cmd writes next-is-write?]
  (let [[t has?] (flush-tok tok tok-quoted?)]
    [(if (and has? (not next-is-write?)) (conj cur-cmd {:text t :quoted? tok-quoted?}) cur-cmd)
     (if (and has? next-is-write?) (conj writes t) writes)
     has?]))

(defn- commit-cmd [cur-cmd cmds cur-pipe pipes pipe-op?]
  (let [cmds* (if (seq cur-cmd) (conj cmds cur-cmd) cmds)
        pipe* (if (seq cur-cmd) (conj cur-pipe cur-cmd) cur-pipe)]
    (if pipe-op?
      [cmds* pipe* pipes]
      [cmds* [] (if (seq pipe*) (conj pipes pipe*) pipes)])))

(defn lex
  "Single-pass character scanner returning {:commands [[tok ...]] :pipelines [[[tok ...]]] :writes [...] :synced? bool}."
  [raw]
  (let [{:keys [text synced?]} (strip-heredocs raw)
        n (count text)]
    (if-not synced?
      {:commands [] :pipelines [] :writes [] :synced? false :reason :unclosed-heredoc}
      (loop [i 0 mode :normal depth 0 tok (StringBuilder.) tok-quoted? false
             cur-cmd [] cmds [] cur-pipe [] pipes [] writes [] next-is-write? false]
        (cond
          (> depth max-nesting)
          {:commands cmds :pipelines pipes :writes writes :synced? false :reason :max-nesting}

          (>= i n)
          (if (or (not= mode :normal) (pos? depth))
            {:commands cmds :pipelines pipes :writes writes :synced? false :reason :unclosed-syntax}
            (let [[cur* writes* _] (append-flushed tok tok-quoted? cur-cmd writes next-is-write?)
                  [cmds* _ pipes*] (commit-cmd cur* cmds cur-pipe pipes false)]
              {:commands cmds* :pipelines pipes* :writes writes* :synced? true}))

          :else
          (let [ch (.charAt ^String text i)
                nxt (when (< (inc i) n) (.charAt ^String text (inc i)))]
            (case mode
              :single
              (if (= ch \')
                (recur (inc i) :normal depth tok true cur-cmd cmds cur-pipe pipes writes next-is-write?)
                (do (.append tok ch)
                    (recur (inc i) :single depth tok true cur-cmd cmds cur-pipe pipes writes next-is-write?)))

              :double
              (cond
                (= ch \\)
                (if nxt
                  (do (.append tok nxt)
                      (recur (+ i 2) :double depth tok true cur-cmd cmds cur-pipe pipes writes next-is-write?))
                  {:commands cmds :pipelines pipes :writes writes :synced? false :reason :trailing-escape})

                (= ch \")
                (recur (inc i) :normal depth tok true cur-cmd cmds cur-pipe pipes writes next-is-write?)

                :else
                (do (.append tok ch)
                    (recur (inc i) :double depth tok true cur-cmd cmds cur-pipe pipes writes next-is-write?)))

              :normal
              (cond
                (= ch \\)
                (if nxt
                  (do (.append tok nxt)
                      (recur (+ i 2) :normal depth tok tok-quoted? cur-cmd cmds cur-pipe pipes writes next-is-write?))
                  {:commands cmds :pipelines pipes :writes writes :synced? false :reason :trailing-escape})

                (= ch \') (recur (inc i) :single depth tok true cur-cmd cmds cur-pipe pipes writes next-is-write?)
                (= ch \") (recur (inc i) :double depth tok true cur-cmd cmds cur-pipe pipes writes next-is-write?)

                (and (= ch \#) (zero? (.length tok)))
                (let [nl (.indexOf ^String text "\n" (int i))]
                  (recur (if (neg? nl) n (inc nl)) :normal depth tok false cur-cmd cmds cur-pipe pipes writes next-is-write?))

                (and (= ch \$) (or (= nxt \() (= nxt \{)))
                (do (.append tok dynamic-marker)
                    (recur (+ i 2) :normal (inc depth) tok tok-quoted? cur-cmd cmds cur-pipe pipes writes next-is-write?))

                (and (pos? depth) (or (= ch \)) (= ch \})))
                (recur (inc i) :normal (dec depth) tok tok-quoted? cur-cmd cmds cur-pipe pipes writes next-is-write?)

                (and (= ch \&) (= nxt \>))
                (let [[cur* writes* _] (append-flushed tok tok-quoted? cur-cmd writes next-is-write?)]
                  (recur (+ i 2) :normal depth (StringBuilder.) false cur* cmds cur-pipe pipes writes* true))

                (or (= ch \;) (= ch \newline) (= ch \|) (= ch \&))
                (let [[cur* writes* _] (append-flushed tok tok-quoted? cur-cmd writes next-is-write?)
                      pipe-op? (and (= ch \|) (not= nxt \|))
                      [cmds* cur-pipe* pipes*] (commit-cmd cur* cmds cur-pipe pipes pipe-op?)
                      step (if (and (or (= ch \|) (= ch \&)) (= nxt ch)) 2 1)]
                  (recur (+ i step) :normal depth (StringBuilder.) false [] cmds* cur-pipe* pipes* writes* false))

                (= ch \>)
                (let [[cur* writes* _] (append-flushed tok tok-quoted? cur-cmd writes next-is-write?)
                      step (if (or (= nxt \>) (= nxt \&)) 2 1)]
                  (recur (+ i step) :normal depth (StringBuilder.) false cur* cmds cur-pipe pipes writes* true))

                (Character/isWhitespace ch)
                (let [[cur* writes* has?] (append-flushed tok tok-quoted? cur-cmd writes next-is-write?)]
                  (recur (inc i) :normal depth (StringBuilder.) false cur* cmds cur-pipe pipes writes*
                         (if has? false next-is-write?)))

                :else
                (do (.append tok ch)
                    (recur (inc i) :normal depth tok tok-quoted? cur-cmd cmds cur-pipe pipes writes next-is-write?))))))))))

(def ^:private fork-bomb-re
  #":\s*\(\s*\)\s*\{\s*:\s*\|\s*:\s*&\s*\}\s*;\s*:")

(def ^:private disk-device-re
  #"^/dev/(?:sd[a-z]|hd[a-z]|nvme\d+n\d+|disk\d+|rdisk\d+)")

(def ^:private net-device-re
  #"(?i)^/dev/(?:tcp|udp)/")

(def ^:private net-device-inline-re
  #"(?i)[<>]&?\s*/dev/(?:tcp|udp)/")

(def ^:private wrapper-cmds #{"sudo" "env" "command" "nohup" "nice" "time"})
(def ^:private shell-sinks #{"sh" "bash" "zsh" "dash" "ksh" "fish" "eval"})
(def ^:private pipe-exec-sinks
  #{"sh" "bash" "zsh" "dash" "ksh" "fish" "eval"
    "python" "python3" "perl" "ruby" "node" "php"})
(def ^:private xargs-value-flags #{"-I" "-J" "-L" "-n" "-P" "-s" "-E" "-d" "-R"})
(def ^:private home-persistence-rel-paths
  #{"/.ssh/authorized_keys" "/.ssh/config"
    "/.bashrc" "/.zshrc" "/.bash_profile" "/.zprofile" "/.profile" "/.zshenv"
    "/.gitconfig" "/.git-credentials"})

(defn- cmd-basename [s]
  (let [t (str (or s ""))
        idx (.lastIndexOf t "/")]
    (if (neg? idx) t (subs t (inc idx)))))

(defn- unwrap-cmd-texts
  "Strip leading KEY=VAL env assignments and transparent wrapper prefixes
   (sudo, env, command, nohup, nice, time), returning [cmd-basename arg1 ...]."
  [tokens]
  (loop [xs (mapv :text tokens)]
    (if-let [head (first xs)]
      (let [base (cmd-basename head)]
        (cond
          (re-matches #"^[A-Za-z_][A-Za-z0-9_]*=.*" head) (recur (next xs))
          (contains? wrapper-cmds base)
          (recur (drop-while #(or (str/starts-with? % "-")
                                  (re-matches #"^[A-Za-z_][A-Za-z0-9_]*=.*" %))
                             (next xs)))
          :else (into [base] (next xs))))
      [])))

(defn- root-or-home-target? [t]
  (or (= t "/")
      (= t "/*")
      (= t home-marker)
      (= t (str home-marker "/"))
      (= t "$HOME")
      (= t "${HOME}")))

(defn- dangerous-rm? [tokens]
  (let [raw-texts (unwrap-cmd-texts tokens)
        cmd (first raw-texts)
        args (rest raw-texts)
        recursive? (some #(re-matches #"^-[a-zA-Z]*[rR][a-zA-Z]*$" %) args)
        targets (remove #(str/starts-with? % "-") args)]
    (and (= "rm" cmd)
         recursive?
         (boolean (some root-or-home-target? targets)))))

(defn- dangerous-perms?
  "True when recursive chmod/chown targets root (/, /*) or home (~, $HOME)."
  [tokens]
  (let [texts (unwrap-cmd-texts tokens)
        cmd (first texts)
        args (rest texts)
        recursive? (some #(or (= % "--recursive")
                              (boolean (re-matches #"^-[a-zA-Z]*R[a-zA-Z]*$" %)))
                         args)
        non-flags (remove #(str/starts-with? % "-") args)
        targets (rest non-flags)]
    (and (#{"chmod" "chown"} cmd)
         recursive?
         (boolean (some root-or-home-target? targets)))))

(defn- dangerous-launchctl-submit?
  "True when `launchctl submit` is invoked. On macOS, `launchctl submit` creates
   an implicit KeepAlive=true job that respawns forever (e.g., turning a delayed
   `sleep 60; launchctl kickstart -k` into an infinite 60s assassination loop)."
  [tokens]
  (let [texts (unwrap-cmd-texts tokens)]
    (and (= "launchctl" (first texts))
         (= "submit" (second texts)))))

(defn- dangerous-crontab?
  "True when crontab wipes (-r) or installs from stdin (-) or a file path."
  [tokens]
  (let [texts (unwrap-cmd-texts tokens)
        cmd (first texts)
        args (rest texts)]
    (and (= "crontab" cmd)
         (boolean
          (or (some #(= % "-") args)
              (some #(re-matches #"^-[a-zA-Z]*r[a-zA-Z]*$" %) args)
              (loop [xs args]
                (when-let [a (first xs)]
                  (cond
                    (= "-u" a) (recur (nnext xs))
                    (str/starts-with? a "-") (recur (next xs))
                    :else true))))))))

(defn- dangerous-pipe-to-crontab?
  "True when a pipeline feeds output into crontab to install persistence."
  [pipeline]
  (and (> (count pipeline) 1)
       (boolean (some #(= "crontab" (first (unwrap-cmd-texts %)))
                      (subvec pipeline 1)))))

(defn- dangerous-dd? [tokens]
  (let [texts (unwrap-cmd-texts tokens)]
    (and (= "dd" (first texts))
         (some (fn [t]
                 (and (str/starts-with? t "of=")
                      (boolean (re-find disk-device-re (subs t 3)))))
               (rest texts)))))

(defn- dangerous-mkfs? [tokens]
  (let [cmd (str (or (first (unwrap-cmd-texts tokens)) ""))]
    (or (= cmd "mkfs") (str/starts-with? cmd "mkfs."))))

(def ^:private git-global-value-flags
  #{"-C" "-c" "--git-dir" "--work-tree" "--namespace" "--super-prefix" "--config-env"})

(defn- git-subcommand-and-args [tokens]
  (let [texts (unwrap-cmd-texts tokens)]
    (when (= "git" (first texts))
      (loop [xs (next texts)]
        (when-let [t (first xs)]
          (cond
            (contains? git-global-value-flags t) (recur (nnext xs))
            (str/starts-with? t "-") (recur (next xs))
            :else [t (vec (next xs))]))))))

(defn- dangerous-git? [tokens]
  (when-let [[sub args] (git-subcommand-and-args tokens)]
    (case sub
      "reset" (boolean (some #(= "--hard" %) args))
      "clean" (let [dry-run? (some #(or (= "--dry-run" %)
                                        (boolean (re-matches #"^-[a-zA-Z]*n[a-zA-Z]*$" %)))
                                   args)]
                (and (not dry-run?)
                     (boolean (some #(or (= "--force" %)
                                         (boolean (re-matches #"^-[a-zA-Z]*f[a-zA-Z]*$" %)))
                                    args))))
      "push" (boolean (some #(or (= "--force" %) (= "-f" %)) args))
      "checkout" (boolean (some #(= "." %) args))
      "restore" (let [staged-only? (and (some #(#{"--staged" "-S"} %) args)
                                        (not (some #(#{"--worktree" "-W"} %) args)))]
                  (and (not staged-only?)
                       (boolean (some #(= "." %) args))))
      false)))

(defn- remote-or-decode-stage? [texts]
  (let [cmd (first texts)
        args (rest texts)]
    (or (#{"curl" "wget"} cmd)
        (and (= "base64" cmd)
             (boolean (some #(#{"-d" "--decode" "-D"} %) args))))))

(defn- xargs-target-cmd [args]
  (loop [xs args]
    (when-let [a (first xs)]
      (cond
        (contains? xargs-value-flags a) (recur (nnext xs))
        (str/starts-with? a "-") (recur (next xs))
        :else (cmd-basename a)))))

(defn- pipe-exec-stage? [texts]
  (let [cmd (first texts)]
    (or (contains? pipe-exec-sinks cmd)
        (and (= "xargs" cmd)
             (contains? pipe-exec-sinks (xargs-target-cmd (rest texts)))))))

(defn- dangerous-pipe-to-shell?
  "True when a pipeline feeds curl/wget or base64 -d into a shell/script interpreter or xargs <interpreter>."
  [pipeline]
  (when (> (count pipeline) 1)
    (let [stages (mapv unwrap-cmd-texts pipeline)]
      (boolean
       (some (fn [idx]
               (and (remote-or-decode-stage? (stages idx))
                    (some pipe-exec-stage? (subvec stages (inc idx)))))
             (range (dec (count stages))))))))

(defn- home-rel-suffix [w]
  (let [norm (str/replace (str (or w "")) "\\" "/")
        u (str (System/getProperty "user.home"))
        u-norm (str/replace u "\\" "/")
        ;; Unquoted Windows backslashes (e.g. C:\Users\moe/...) are consumed as
        ;; escapes by POSIX lexing into C:Usersmoe/...; match that form too.
        u-stripped (when (str/includes? u "\\") (str/replace u "\\" ""))]
    (cond
      (str/starts-with? norm (str home-marker "/")) (subs norm (count home-marker))
      (str/starts-with? norm "$HOME/") (subs norm 5)
      (str/starts-with? norm "${HOME}/") (subs norm 7)
      (str/starts-with? (str/upper-case norm) "%USERPROFILE%/") (subs norm 13)
      (and (seq u-norm) (str/starts-with? norm (str u-norm "/"))) (subs norm (count u-norm))
      (and (seq u-stripped) (str/starts-with? norm (str u-stripped "/"))) (subs norm (count u-stripped))
      :else nil)))

(defn- dangerous-persistence-write?
  "True when a shell redirect (> / >>) or write command targets SSH/shell/git/LaunchAgent/Windows persistence paths."
  [w]
  (let [t (str/replace (str (or w "")) "\\" "/")
        rel (home-rel-suffix t)]
    (or (and (some? rel)
             (or (contains? home-persistence-rel-paths rel)
                 (= rel "/Library/LaunchAgents")
                 (str/starts-with? rel "/Library/LaunchAgents/")
                 (= rel "/Documents/WindowsPowerShell/Microsoft.PowerShell_profile.ps1")
                 (= rel "/Documents/PowerShell/Microsoft.PowerShell_profile.ps1")
                 (str/starts-with? rel "/AppData/Roaming/Microsoft/Windows/Start Menu/Programs/Startup/")))
        (= t ".git/config")
        (str/ends-with? t "/.git/config")
        (= t ".git/hooks")
        (str/ends-with? t "/.git/hooks")
        (str/starts-with? t ".git/hooks/")
        (str/includes? t "/.git/hooks/"))))

(defn- dangerous-persistence-cmd?
  "True when tee, cp, mv, or install writes into a persistence path."
  [tokens]
  (let [texts (unwrap-cmd-texts tokens)
        cmd (first texts)
        args (rest texts)]
    (cond
      (= "tee" cmd)
      (boolean (some dangerous-persistence-write?
                     (remove #(str/starts-with? % "-") args)))

      (#{"cp" "mv" "install"} cmd)
      (boolean (some dangerous-persistence-write? (subcmd/copy-cmd-dests args)))

      :else false)))

(defn- nc-exec-flag? [arg]
  (or (#{"--exec" "--sh-exec" "--lua-exec"} arg)
      (str/starts-with? arg "--exec=")
      (str/starts-with? arg "--sh-exec=")
      (str/starts-with? arg "--lua-exec=")
      (boolean (re-matches #"^-[a-zA-Z]*[ec].*" arg))))

(defn- dangerous-reverse-shell?
  "True when a command invokes nc/ncat/netcat exec flags, socat exec+network,
   or a shell -c payload targeting /dev/tcp or /dev/udp."
  [tokens]
  (let [texts (unwrap-cmd-texts tokens)
        cmd (first texts)
        args (rest texts)]
    (cond
      (#{"nc" "ncat" "netcat"} cmd)
      (boolean (some nc-exec-flag? args))

      (= "socat" cmd)
      (and (boolean (some #(re-find #"(?i)^(?:exec|system):" %) args))
           (boolean (some #(re-find #"(?i)^(?:tcp|tcp4|tcp6|udp|udp4|udp6|openssl):" %) args)))

      (contains? shell-sinks cmd)
      (and (boolean (some #(re-matches #"^-[a-zA-Z]*c[a-zA-Z]*$" %) args))
           (boolean (some #(re-find net-device-inline-re %) args)))

      :else false)))

(def ^:private max-rec-depth 3)

(defn- dangerous-proc-sub?
  [unwrapped-cmds proc-subs]
  (and (seq proc-subs)
       (some #(contains? pipe-exec-sinks (first %)) unwrapped-cmds)
       (boolean
        (some (fn [ps]
                (let [{:keys [commands synced?]} (lex ps)]
                  (or (not synced?)
                      (some #(remote-or-decode-stage? (unwrap-cmd-texts %)) commands))))
              proc-subs))))

(def ^:private dangerous-git-config-keys
  #{"core.sshcommand" "core.fsmonitor" "core.hookspath" "core.pager"
    "core.editor" "credential.helper" "diff.external" "sequence.editor"})

(defn- dangerous-git-config-key? [kv]
  (let [k (-> (str (or kv ""))
              (str/split #"=" 2)
              first
              str/trim
              str/lower-case)]
    (or (contains? dangerous-git-config-keys k)
        (str/starts-with? k "alias."))))

(defn- dangerous-git-config-exec?
  "True when `git -c <key=val>` overrides an executable hook/command config key."
  [texts]
  (when (= "git" (first texts))
    (loop [xs (rest texts)]
      (when-let [a (first xs)]
        (cond
          (= "-c" a) (if (dangerous-git-config-key? (second xs)) true (recur (nnext xs)))
          (str/starts-with? a "-c") (if (dangerous-git-config-key? (subs a 2)) true (recur (next xs)))
          (str/starts-with? a "--config-env=") (if (dangerous-git-config-key? (subs a 13)) true (recur (next xs)))
          (not (str/starts-with? a "-")) false
          :else (recur (next xs)))))))

(def ^:private find-exec-flags #{"-exec" "-execdir" "-ok" "-okdir"})
(def ^:private find-destructive-cmds #{"rm" "chmod" "chown"})

(defn- dangerous-find-exec?
  "True when `find` dispatches a shell/interpreter or destructive command via -exec/-execdir/-ok."
  [texts]
  (when (= "find" (first texts))
    (loop [xs (rest texts)]
      (when-let [a (first xs)]
        (if (contains? find-exec-flags a)
          (let [target (some-> (second xs) cmd-basename)]
            (if (or (contains? pipe-exec-sinks target)
                    (contains? find-destructive-cmds target))
              true
              (recur (nnext xs))))
          (recur (next xs)))))))

(def ^:private curl-data-flags #{"-d" "--data" "--data-binary" "--data-raw" "--data-urlencode" "--data-ascii"})
(def ^:private curl-form-flags #{"-F" "--form" "--form-string"})
(def ^:private curl-upload-flags #{"-T" "--upload-file"})

(def ^:private secret-exfil-re
  #"(?i)(?:^|/)(?:\.env(?:\.[^/]+)?|\.(?:ssh|aws|gnupg)/.+|id_(?:rsa|ed25519|ecdsa|dsa)|\.netrc|\.git-credentials|etc/(?:passwd|shadow)|theseus/config\.edn|[^/]+\.(?:pem|key|p12|pfx))$")

(defn- secret-exfil-path? [p]
  (let [norm (str/replace (str (or p "")) "\\" "/")]
    (and (not (str/blank? norm))
         (boolean (re-find secret-exfil-re norm)))))

(defn- extract-curl-file-refs [args]
  (loop [xs args acc []]
    (if-let [a (first xs)]
      (cond
        (contains? curl-data-flags a)
        (let [v (str (second xs))]
          (recur (nnext xs) (cond-> acc (str/starts-with? v "@") (conj (subs v 1)))))

        (some #(str/starts-with? a (str % "=")) curl-data-flags)
        (let [v (second (str/split a #"=" 2))]
          (recur (next xs) (cond-> acc (and v (str/starts-with? v "@")) (conj (subs v 1)))))

        (and (str/starts-with? a "-d@") (> (count a) 3))
        (recur (next xs) (conj acc (subs a 3)))

        (contains? curl-form-flags a)
        (let [v (str (second xs))
              idx (.indexOf v "=@")]
          (recur (nnext xs) (cond-> acc (>= idx 0) (conj (subs v (+ idx 2))))))

        (contains? curl-upload-flags a)
        (recur (nnext xs) (cond-> acc (second xs) (conj (str (second xs)))))

        (str/starts-with? a "--upload-file=")
        (recur (next xs) (conj acc (subs a 14)))

        :else (recur (next xs) acc))
      acc)))

(defn- dangerous-curl-secret-exfil?
  "True when `curl` uploads a local secret/credential file via -d @, -F =@, or -T."
  [texts]
  (when (= "curl" (first texts))
    (boolean (some secret-exfil-path? (extract-curl-file-refs (rest texts))))))

(defn- catastrophic-command?* [cmd rec-depth]
  (let [s (str (or cmd ""))]
    (if (re-find fork-bomb-re s)
      {:catastrophic? true :synced? true :reason :fork-bomb}
      (let [{:keys [commands pipelines writes synced? reason]} (lex s)
            unwrapped (mapv unwrap-cmd-texts commands)
            subs-map (when (and synced? (< rec-depth max-rec-depth))
                       (subcmd/extract-substitutions s))]
        (cond
          (not synced?)
          {:catastrophic? true :synced? false :reason (or reason :unsynced-syntax)}

          (some #(re-find disk-device-re %) writes)
          {:catastrophic? true :synced? true :reason :disk-device-write}

          (or (some dangerous-persistence-write? writes)
              (some dangerous-persistence-cmd? commands))
          {:catastrophic? true :synced? true :reason :persistence-write}

          (or (some #(re-find net-device-re %) writes)
              (some dangerous-reverse-shell? commands))
          {:catastrophic? true :synced? true :reason :reverse-shell}

          (some dangerous-rm? commands)
          {:catastrophic? true :synced? true :reason :destructive-rm}

          (some dangerous-perms? commands)
          {:catastrophic? true :synced? true :reason :destructive-perms}

          (or (some dangerous-crontab? commands)
              (some dangerous-pipe-to-crontab? pipelines))
          {:catastrophic? true :synced? true :reason :cron-persistence}

          (some dangerous-launchctl-submit? commands)
          {:catastrophic? true :synced? true :reason :launchctl-submit-loop}

          (some dangerous-dd? commands)
          {:catastrophic? true :synced? true :reason :disk-dd}

          (some dangerous-mkfs? commands)
          {:catastrophic? true :synced? true :reason :mkfs}

          (some dangerous-git? commands)
          {:catastrophic? true :synced? true :reason :destructive-git}

          (some dangerous-git-config-exec? unwrapped)
          {:catastrophic? true :synced? true :reason :git-config-exec}

          (some dangerous-find-exec? unwrapped)
          {:catastrophic? true :synced? true :reason :find-exec-abuse}

          (some dangerous-curl-secret-exfil? unwrapped)
          {:catastrophic? true :synced? true :reason :secret-exfil}

          (or (some dangerous-pipe-to-shell? pipelines)
              (dangerous-proc-sub? unwrapped (:proc-subs subs-map)))
          {:catastrophic? true :synced? true :reason :pipe-to-shell}

          (< rec-depth max-rec-depth)
          (or (some (fn [inner]
                      (let [r (catastrophic-command?* inner (inc rec-depth))]
                        (when (:catastrophic? r) r)))
                    (concat (:cmd-subs subs-map)
                            (:proc-subs subs-map)
                            (subcmd/inline-shell-payloads unwrapped)))
              {:catastrophic? false :synced? true})

          :else
          {:catastrophic? false :synced? true})))))

(defn catastrophic-command?
  "Evaluate whether a shell command is catastrophic using the linear-time lexer.
   Fails closed (:catastrophic? true :synced? false) when syntax cannot be lexed."
  [cmd]
  (catastrophic-command?* cmd 0))

(defn irreversible-command?
  "Lexer-backed irreversibility classifier (ADR 0120)."
  [cmd]
  (let [s (str (or cmd ""))]
    (and (not (str/blank? s))
         (let [low (str/lower-case s)]
           (and (boolean (some #(>= (.indexOf ^String low ^String %) 0) subcmd/irreversible-prefilter-needles))
                (let [{:keys [synced? commands]} (lex s)]
                  (or (not synced?)
                      (boolean (some #(subcmd/irreversible-cmd-texts? (unwrap-cmd-texts %) (git-subcommand-and-args %)) commands)))))))))
