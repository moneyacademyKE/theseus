(ns bb-agent.skill-manage
  "Taint-gated self-authoring `skill_manage` tool (v2.24.0, ADR 0225).

   Manages portable `SKILL.md` files under `<home>/skills/<slug>/SKILL.md`
   with strict slug validation, size bounds, YAML frontmatter generation,
   and mandatory `security/memory-trust-verdict` + provenance gating."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.knowledge :as knowledge]
            [bb-agent.security :as sec]
            [bb-agent.tool.common :as common]
            [clojure.string :as str]))

(def ^:private slug-re #"^[a-z0-9][a-z0-9-]{1,48}$")
(def ^:private max-desc-chars 240)
(def ^:private max-body-chars 12000)
(def ^:private untrusted-provs #{:web :group :external :untrusted})

(defn skills-root []
  (fs/path (config/home) "skills"))

(defn valid-slug? [s]
  (boolean (and (string? s) (re-matches slug-re s))))

(defn- skill-file [slug]
  (fs/path (skills-root) slug "SKILL.md"))

(defn- parse-frontmatter [text]
  (if-let [[_ fm body] (re-matches #"(?s)^---\r?\n(.*?)\r?\n---\r?\n?(.*)$" (str (or text "")))]
    (let [name-m (second (re-find #"(?m)^name:\s*(.+?)\s*$" fm))
          desc-m (second (re-find #"(?m)^description:\s*(.+?)\s*$" fm))]
      {:name name-m :description desc-m :body (str/trim body)})
    {:body (str/trim (str (or text "")))}))

(defn list-skills []
  (let [root (skills-root)]
    (if-not (fs/directory? root)
      []
      (->> (fs/list-dir root)
           (filter fs/directory?)
           (keep (fn [d]
                   (let [slug (str (fs/file-name d))
                         sf (fs/path d "SKILL.md")]
                     (when (and (valid-slug? slug) (fs/regular-file? sf))
                       (let [{:keys [description]} (parse-frontmatter (slurp (str sf)))]
                         {:name slug :description (or description "") :path (str sf)})))))
           (sort-by :name)
           vec))))

(defn read-skill [slug]
  (when (valid-slug? slug)
    (let [sf (skill-file slug)]
      (when (fs/regular-file? sf)
        (assoc (parse-frontmatter (slurp (str sf))) :name slug :path (str sf))))))

(defn save-skill!
  "Create or update `<home>/skills/<slug>/SKILL.md` after strict slug, size,
   provenance, and `security/memory-trust-verdict` checks."
  [{:keys [name description body provenance exposure user-messages]}]
  (let [slug (some-> name str str/trim str/lower-case)
        desc (some-> description str (str/replace #"[\r\n]+" " ") str/trim)
        content (some-> body str str/trim)
        prov (keyword (or provenance :explicit))
        untrusted? (or (contains? untrusted-provs prov)
                       (boolean (:external? exposure))
                       (boolean (:suspicious? exposure)))]
    (cond
      (not (valid-slug? slug))
      {:ok? false :error "Invalid skill name: use 2-49 lowercase alphanumeric/hyphen chars"}

      (or (str/blank? desc) (> (count desc) max-desc-chars))
      {:ok? false :error (str "Skill description must be 1.." max-desc-chars " chars")}

      (or (str/blank? content) (> (count content) max-body-chars))
      {:ok? false :error (str "Skill body must be 1.." max-body-chars " chars")}

      untrusted?
      {:ok? false :blocked? true :reason :untrusted-provenance
       :error "Refused: untrusted/tainted turns cannot author or modify skills"}

      :else
      (let [verdict (sec/memory-trust-verdict (str desc "\n" content) exposure user-messages)]
        (if-not (:allowed? verdict)
          {:ok? false :blocked? true :reason (:reason verdict) :verdict verdict
           :error (str "Refused by trust gate: " (clojure.core/name (or (:reason verdict) :blocked)))}
          (let [sf (skill-file slug)
                existed? (fs/regular-file? sf)
                ;; An overwrite is an in-place edit of a skill the agent wrote, so
                ;; the bytes it replaces are kept beside it (steal: paoding-skillforge,
                ;; SnapshotStore — "每轮进化前可存快照，坏进化可回退"). First save: nil.
                snapshot (when existed? (knowledge/snapshot-unless-same-second! (str sf)))
                md (str "---\nname: " slug "\ndescription: " desc "\n---\n\n" content "\n")]
            (fs/create-dirs (fs/parent sf))
            (aio/write-private-file! (str sf) md)
            {:ok? true :name slug :path (str sf) :updated? existed? :snapshot snapshot}))))))

(defn delete-skill! [slug]
  (if-not (valid-slug? slug)
    {:ok? false :error "Invalid skill name"}
    (let [dir (fs/path (skills-root) slug)]
      (if (fs/directory? dir)
        (do (fs/delete-tree dir) {:ok? true :deleted? true :name slug})
        {:ok? true :deleted? false :name slug}))))

(defn handle-tool
  "Native `skill_manage` tool handler wired into `autonomy-wiring/tool-handlers`."
  [args]
  (let [act (str (or (:action args) "list"))]
    (case act
      "list"
      (let [xs (list-skills)]
        (common/ok-result "skill_manage" {:skills xs :count (count xs)
                                          :output (if (empty? xs)
                                                    "(no managed skills)"
                                                    (str/join "\n" (map #(str "• " (:name %) ": " (:description %)) xs)))}))

      "read"
      (if-let [sk (read-skill (str (or (:name args) "")))]
        (common/ok-result "skill_manage" (assoc sk :output (:body sk)))
        (common/error-result "skill_manage" (str "Skill not found: " (:name args)) {}))

      "save"
      (let [res (save-skill! (select-keys args [:name :description :body :provenance :exposure :user-messages]))]
        (if (:ok? res)
          (common/ok-result "skill_manage" (assoc res :output (str "Saved skill " (:name res) " -> " (:path res))))
          (common/error-result "skill_manage" (:error res) (dissoc res :ok? :error))))

      "delete"
      (let [res (delete-skill! (str (or (:name args) "")))]
        (if (:ok? res)
          (common/ok-result "skill_manage" (assoc res :output (str "Deleted=" (:deleted? res))))
          (common/error-result "skill_manage" (:error res) {})))

      (common/error-result "skill_manage" (str "Unknown skill_manage action: " act) {}))))
