(ns bb-agent.model-picker
  "The Telegram model picker: two steps, one message.

   Step 1 lists every provider in config. A tap edits that same message into
   step 2: one button per model the provider serves, `page-size` to a page,
   narrowable by name. Everything above `handle-callback!` is pure data —
   catalogue merge, paging, filter, message text, keyboards, callback codec.
   The tap handler at the bottom is the only seam that touches Telegram or the
   session store."
  (:require [bb-agent.model :as model]
            [bb-agent.model-commands :as commands]
            [bb-agent.recovered-failure :as recovered]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-group :as group]
            [bb-agent.telegram-guard :as guard]
            [bb-agent.telegram-rich :as tr]
            [clojure.string :as str]))

(def page-size 20)
(def ^:private max-callback-bytes 64)

(defn- utf8-len [s] (count (.getBytes (str s) "UTF-8")))

;; ── catalogue ────────────────────────────────────────────────────────────────

(defn merge-catalogue
  "Ordered, deduped model ids: `seed` first, then every live id the seed lacks.
   `current` is guaranteed present — fronted when the lists do not carry it, and
   the whole list when nothing else is known."
  [seed live current]
  (let [ordered (->> (concat seed live) (map str) (remove str/blank?) distinct vec)]
    (cond
      (str/blank? (str current)) ordered
      (some #{current} ordered) ordered
      (empty? ordered) [current]
      :else (vec (cons current ordered)))))

;; ── paging and filter ────────────────────────────────────────────────────────

(defn page-of
  "One page of `models` under a case-insensitive substring `filter`.
   An out-of-range page clamps to the last page that exists."
  [models page filter]
  (let [needle (some-> filter str str/trim not-empty str/lower-case)
        matched (cond->> (vec (map str models))
                  needle (filterv #(str/includes? (str/lower-case %) needle)))
        total-pages (max 1 (long (Math/ceil (/ (count matched) (double page-size)))))
        page (min (max 0 (long (or page 0))) (dec total-pages))]
    {:models (vec (take page-size (drop (* page page-size) matched)))
     :page page
     :total-pages total-pages
     :matched (count matched)
     :filter needle}))

(defn has-prev? [page] (pos? (:page page)))
(defn has-next? [page] (< (inc (:page page)) (:total-pages page)))

;; ── callback codec (Telegram caps callback_data at 64 bytes) ─────────────────

(defn provider-callback [provider] (str "provider:" (name provider)))

(defn model-callback
  "Data for one model button. A literal id that would overflow Telegram's cap
   is encoded as its position on the rendered page instead."
  [provider model index]
  (let [literal (str "model:" (name provider) "|" model)]
    (if (<= (utf8-len literal) max-callback-bytes)
      literal
      (str "model:" (name provider) "|#" index))))

(defn nav-callback
  "Data for a paging button. The filter rides along only when it fits: a page
   that lost its filter shows more models than intended, a truncated one would
   show the wrong ones."
  [provider page filter]
  (let [base (str "mp:" page "|" (name provider))]
    (if (and (seq filter) (<= (utf8-len (str base "|" filter)) max-callback-bytes))
      (str base "|" filter)
      base)))

(defn parse-callback
  "Decode one tap, or nil when the data is not the picker's."
  [data]
  (when (string? data)
    (cond
      (= "noop" data) {:op :noop}

      (str/starts-with? data "provider:")
      {:op :provider :provider (subs data 9)}

      (str/starts-with? data "mp:")
      (let [[page provider filter] (str/split (subs data 3) #"\|" 3)]
        (when (and provider (re-matches #"\d+" (str page)))
          {:op :page :page (Long/parseLong page) :provider provider
           :filter (not-empty filter)}))

      (str/starts-with? data "model:")
      (let [[provider token] (str/split (subs data 6) #"\|" 2)]
        (when (and provider (seq token))
          (if (str/starts-with? token "#")
            {:op :model :provider provider
             :index (try (Long/parseLong (subs token 1)) (catch Exception _ nil))}
            {:op :model :provider provider :model token})))

      :else nil)))

;; ── what was on screen ───────────────────────────────────────────────────────

(def ^:private rendered (atom {}))

(defn remember-rendered!
  "Record the page a provider's picker just drew, so a position-encoded button
   resolves against exactly what the user was looking at."
  [provider models]
  (swap! rendered assoc (name provider) (vec models))
  (vec models))

(defn clear-rendered! [] (reset! rendered {}))

(defn resolve-index [provider index]
  (get-in @rendered [(name provider) index]))

(defn resolve-selection
  "The model a `model:` tap names. nil when a position-encoded button outlived
   the list it was drawn from (a restart between render and tap): refusing is
   the only honest answer, because the catalogue may have moved under it."
  [{:keys [provider model index]}]
  (or model (when (integer? index) (resolve-index provider index))))

;; ── menus ────────────────────────────────────────────────────────────────────

(defn providers-menu
  "Step 1: one button per provider whose name fits Telegram's payload.
   No providers means no keyboard — the text says so instead of drawing an
   empty inline keyboard."
  [providers current-provider current-model]
  (let [ps (sort-by name (remove nil? providers))
        tappable (filterv #(<= (utf8-len (provider-callback %)) max-callback-bytes) ps)
        current (some-> current-provider name)
        head (str "🤖 *Model routing*\nCurrent: `" current " / " current-model "`\n")]
    (if (empty? ps)
      {:text (str head "\nNo providers configured — add `:providers` to config.edn.")
       :keyboard nil
       :providers []}
      {:text (str head
                  (count tappable) " provider(s) configured.\n\n"
                  "Tap a provider below (✓ = current)."
                  (when (< (count tappable) (count ps))
                    (str "\n\nSome provider names exceed Telegram's 64-byte button payload — "
                         "use `/model <provider>/<model>`.")))
       :keyboard {:inline_keyboard
                  (mapv (fn [p]
                          [{:text (str (when (= (name p) current) "✓ ") (name p))
                            :callback_data (provider-callback p)}])
                        tappable)}
       :providers (vec tappable)})))

(defn page-text
  "Message body for one page: heading, current, page/filter status, hint. Never
   an enumeration — the buttons carry the models, and a long catalogue in text
   is what overflows Telegram's message limit."
  [provider current-model total {:keys [models page total-pages matched filter]}]
  (let [head (str "🤖 *" (name provider) " models*\nCurrent: `" (or current-model "—") "`")]
    (cond
      (and (empty? models) filter)
      (str head "\n\nNo model matches `" filter "` (of " total ").")

      (empty? models)
      (str head "\n\nThis provider advertises no models.")

      :else
      (str head "\n"
           (if filter
             (str "Filter: `" filter "` — " matched " of " total " match")
             (str matched " available"))
           (when (> total-pages 1)
             (str "\nPage " (inc page) "/" total-pages " — use ◀ ▶ to page"))
           "\n\nTap a model below (✓ = current)."
           (when (> total-pages 1) "\n`/models filter <text>` narrows by name.")))))

(defn page-keyboard
  "Rows for one page plus its navigation row, recording the page as rendered."
  [provider current-model page]
  (let [{:keys [models total-pages filter] :as pg} page
        rows (mapv (fn [[i m]]
                     [{:text (str (when (= m current-model) "✓ ") m)
                       :callback_data (model-callback provider m i)}])
                   (map-indexed vector models))
        nav (vec (concat
                  (when (has-prev? pg)
                    [{:text "◀ Prev" :callback_data (nav-callback provider (dec (:page pg)) filter)}])
                  [{:text (str (inc (:page pg)) "/" total-pages) :callback_data "noop"}]
                  (when (has-next? pg)
                    [{:text "Next ▶" :callback_data (nav-callback provider (inc (:page pg)) filter)}])))]
    (remember-rendered! provider models)
    {:inline_keyboard (cond-> rows (> total-pages 1) (conj nav))}))

;; ── session-aware menus (the only IO is the live /v1/models fetch) ───────────

(defn session-selection
  "The provider/model this session runs on: its saved override, else config."
  [cfg session-id]
  (let [saved (when (and (string? session-id) (not (str/blank? session-id)))
                (model/load-session-model session-id))]
    {:provider (or (:provider saved) (:provider cfg))
     :model (or (:model saved) (:model cfg))}))

(defn catalogue
  "Models a provider offers: the configured seed first, then the live
   `/v1/models` ids behind it, with `current` guaranteed present."
  [cfg provider current]
  (let [pname (name provider)
        owned? (fn [entry] (= pname (some-> (:provider entry) name)))
        seed (concat (get-in cfg [:providers (keyword provider) :models])
                     (keep #(when (owned? %) (:model %)) (:provider/fallbacks cfg))
                     (keep #(when (owned? %) (:model %)) (:vision-chain cfg))
                     (when (= pname (some-> (:provider cfg) name)) [(:model cfg)]))]
    (merge-catalogue seed (commands/advertised-model-ids cfg (keyword provider)) current)))

(defn model-menu
  "Step 2 for one provider: {:text :keyboard :models :page :catalogue}."
  [cfg session-id provider {:keys [page filter]}]
  (let [p (keyword provider)
        sel (session-selection cfg session-id)
        current (when (= (name p) (some-> (:provider sel) name)) (:model sel))
        all (catalogue cfg p current)
        pg (page-of all page filter)]
    {:text (page-text p current (count all) pg)
     :keyboard (page-keyboard p current pg)
     :models (:models pg)
     :page pg
     :catalogue (count all)}))

(defn command-menu
  "Picker additions for a chat command, or nil when the command keeps its text
   lane as it was. Bare `/models` and bare `/model` keep their own body (the
   routing summary / model list) and only gain the provider keyboard;
   `/models filter <text>` draws the filtered step 2, whose body is the page."
  [cfg session-id text]
  (let [tokens (vec (remove str/blank? (str/split (str (or text "")) #"\s+")))
        cmd (first tokens)
        args (vec (rest tokens))
        sel (session-selection cfg session-id)]
    (cond
      (and (contains? #{"/models" "/model"} cmd) (empty? args))
      {:keyboard (:keyboard (providers-menu (keys (:providers cfg)) (:provider sel) (:model sel)))}

      (and (= "/models" cmd) (= "filter" (first args)) (seq (rest args)) (:provider sel))
      (model-menu cfg session-id (:provider sel) {:filter (str/join " " (rest args))})

      :else nil)))

;; ── taps ─────────────────────────────────────────────────────────────────────

(defn- answer! [tcfg query text]
  (try (delivery/answer-callback-query! tcfg (:id query) text)
       (catch Exception e (recovered/report! :bb-agent.model-picker/answer-callback e))))

(defn- edit! [tcfg query text keyboard]
  (let [msg (:message query)]
    (when (and (get-in msg [:chat :id]) (:message_id msg))
      (try
        (delivery/edit-message-text! tcfg (get-in msg [:chat :id]) (:message_id msg)
                                     (first (tr/split-message-html-safe (tr/to-html text)))
                                     (cond-> {:parse-mode "HTML"}
                                       keyboard (assoc :reply-markup keyboard)))
        (catch Exception e (recovered/report! :bb-agent.model-picker/edit-message e))))))

(defn- switch!
  "Persist the choice for this session — the same seam inline auto-switch and
   `/model` use — and settle the message. A tap never rewrites global config:
   it changes one session's routing."
  [tcfg query session-id provider model]
  (let [p (keyword provider)]
    (model/save-session-model! session-id p model)
    (answer! tcfg query (str "✅ " (name p) " / " model))
    (edit! tcfg query
           (str "🤖 *Model switched*\n" (name p) " / `" model "`\n\n"
                "Persisted for this session — the next message runs on it.")
           nil)))

(defn handle-callback!
  "Answer one picker tap. Returns true when the data was the picker's and nil
   for foreign taps, so the approval lane still sees everything else."
  [cfg update]
  (when-let [query (:callback_query update)]
    (when-let [tap (parse-callback (:data query))]
      (let [tcfg (:telegram cfg)
            session-id (some-> (:message query) group/session-id)]
        (if-not (guard/callback-allowed? cfg query)
          (answer! tcfg query "Not authorized")
          (case (:op tap)
            :noop (answer! tcfg query "Page indicator")

            :provider
            (let [menu (model-menu cfg session-id (:provider tap) {})]
              (if (= 1 (:catalogue menu))
                ;; A provider with one model has nothing to pick: the button the
                ;; user just tapped IS the choice.
                (switch! tcfg query session-id (:provider tap) (first (:models menu)))
                (do (answer! tcfg query (str (name (keyword (:provider tap))) " models"))
                    (edit! tcfg query (:text menu) (:keyboard menu)))))

            :page
            (let [menu (model-menu cfg session-id (:provider tap)
                                   {:page (:page tap) :filter (:filter tap)})]
              (answer! tcfg query "Page updated")
              (edit! tcfg query (:text menu) (:keyboard menu)))

            :model
            (if-let [chosen (resolve-selection tap)]
              (switch! tcfg query session-id (:provider tap) chosen)
              (answer! tcfg query "That button is stale — send /models again."))))
        true))))
