(ns bb-agent.model-picker-test
  "The model picker as data: catalogue merge, paging/filter, keyboards, the
   callback codec and its tap handler."
  (:require [bb-agent.model :as model]
            [bb-agent.model-commands :as commands]
            [bb-agent.model-picker :as picker]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-guard :as guard]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- config []
  {:provider :infered-router
   :model "auto"
   :provider/fallbacks [{:provider "infered-router" :model "infered/auto"}]
   :vision-chain [{:provider :infered-router :model "infered/vision"}]
   :providers {:infered-router {:base-url "https://router.test/v1"}
               :opencrabs {:base-url "https://inference.test/v1" :models ["deepseek-v4.1-flash"]}}})

(deftest merge-catalogue-orders-seed-then-live-and-keeps-current
  (testing "seed order survives, live ids append, duplicates collapse"
    (is (= ["seed-a" "seed-b" "live-c"]
           (picker/merge-catalogue ["seed-a" "seed-b"] ["seed-b" "live-c"] nil))))
  (testing "current already in the list does not move"
    (is (= ["a" "b"] (picker/merge-catalogue ["a" "b"] [] "b"))))
  (testing "an absent current is fronted so the ✓ button always exists"
    (is (= ["current" "a" "b"] (picker/merge-catalogue ["a"] ["b"] "current"))))
  (testing "nothing but current still yields a one-model menu"
    (is (= ["only"] (picker/merge-catalogue [] [] "only"))))
  (testing "blank seed and live ids are ignored"
    (is (= ["a"] (picker/merge-catalogue ["" nil "a"] ["  "] nil)))))

(deftest page-of-pages-filters-and-clamps
  (let [models (mapv #(str "m-" %) (range 45))]
    (testing "20 to a page, in catalogue order"
      (let [p0 (picker/page-of models 0 nil)
            p2 (picker/page-of models 2 nil)]
        (is (= 20 (count (:models p0))))
        (is (= "m-0" (first (:models p0))))
        (is (= 3 (:total-pages p0)))
        (is (= 5 (count (:models p2))))
        (is (= "m-40" (first (:models p2))))
        (is (= 45 (:matched p0)))))
    (testing "an out-of-range page clamps to the last page that exists"
      (let [p (picker/page-of models 99 nil)]
        (is (= 2 (:page p)))
        (is (= 5 (count (:models p))))))
    (testing "the filter is a case-insensitive substring over the full id"
      (let [p (picker/page-of ["Claude-Opus" "claude-sonnet" "gpt-5"] 0 "CLAUDE")]
        (is (= ["Claude-Opus" "claude-sonnet"] (:models p)))
        (is (= 2 (:matched p)))
        (is (= "claude" (:filter p)))))
    (testing "no match still reports one empty page"
      (let [p (picker/page-of ["gpt-5"] 3 "nope")]
        (is (empty? (:models p)))
        (is (= 0 (:page p)))
        (is (= 1 (:total-pages p)))
        (is (= 0 (:matched p)))))
    (testing "an empty catalogue is one empty page"
      (is (= {:models [] :page 0 :total-pages 1 :matched 0 :filter nil}
             (picker/page-of [] 0 nil))))))

(deftest callback-codec-fits-telegrams-seventy-byte-cap
  (testing "short ids ride literally"
    (is (= "model:opencrabs|deepseek-v4.1-flash"
           (picker/model-callback :opencrabs "deepseek-v4.1-flash" 3))))
  (testing "a long id becomes its page position"
    (let [long-id (str "vendor/" (apply str (repeat 60 "x")))
          data (picker/model-callback :opencrabs long-id 7)]
      (is (= "model:opencrabs|#7" data))
      (is (<= (count (.getBytes data "UTF-8")) 64))))
  (testing "nav carries the filter only when it fits"
    (is (= "mp:2|opencrabs|claude" (picker/nav-callback :opencrabs 2 "claude")))
    (let [long-filter (apply str (repeat 80 "f"))
          data (picker/nav-callback :opencrabs 2 long-filter)]
      (is (= "mp:2|opencrabs" data))
      (is (<= (count (.getBytes data "UTF-8")) 64))))
  (testing "parse round-trips every shape and rejects foreign data"
    (is (= {:op :provider :provider "opencrabs"}
           (picker/parse-callback "provider:opencrabs")))
    (is (= {:op :page :page 2 :provider "opencrabs" :filter "claude"}
           (picker/parse-callback "mp:2|opencrabs|claude")))
    (is (= {:op :page :page 0 :provider "opencrabs" :filter nil}
           (picker/parse-callback "mp:0|opencrabs")))
    (is (= {:op :model :provider "opencrabs" :model "deepseek-v4.1-flash"}
           (picker/parse-callback "model:opencrabs|deepseek-v4.1-flash")))
    (is (= {:op :model :provider "opencrabs" :index 7}
           (picker/parse-callback "model:opencrabs|#7")))
    (is (= {:op :noop} (picker/parse-callback "noop")))
    (is (nil? (picker/parse-callback "appr:abc")))
    (is (nil? (picker/parse-callback "cockpit:refresh:")))
    (is (nil? (picker/parse-callback nil)))))

(deftest index-encoded-buttons-resolve-against-the-rendered-page
  (picker/clear-rendered!)
  (let [pg (picker/page-of ["a" "b" "c"] 0 nil)]
    (picker/remember-rendered! :opencrabs (:models pg))
    (is (= "b" (picker/resolve-index :opencrabs 1)))
    (is (= "b" (picker/resolve-selection {:op :model :provider "opencrabs" :index 1})))
    (is (= "literal" (picker/resolve-selection {:op :model :provider "opencrabs" :model "literal"})))
    (is (nil? (picker/resolve-index :opencrabs 9)) "out-of-page index is not guessed")
    (picker/clear-rendered!)
    (is (nil? (picker/resolve-selection {:op :model :provider "opencrabs" :index 1}))
        "a restart between render and tap leaves the position unresolvable")))

(deftest providers-menu-marks-the-current-provider
  (let [menu (picker/providers-menu [:opencrabs :infered-router] :infered-router "auto")
        rows (:inline_keyboard (:keyboard menu))]
    (is (str/includes? (:text menu) "Model routing"))
    (is (str/includes? (:text menu) "infered-router / auto"))
    (is (= ["✓ infered-router" "opencrabs"] (mapv #(:text (first %)) rows))
        "sorted for determinism, current carries ✓")
    (is (= "provider:opencrabs" (:callback_data (first (second rows)))))))

(deftest page-menu-marks-current-and-pages
  (picker/clear-rendered!)
  (with-redefs [commands/advertised-model-ids (constantly nil)]
    (let [menu (picker/model-menu {:provider :opencrabs
                                   :model "deepseek-v4.1-flash"
                                   :providers {:opencrabs {:base-url "https://inference.test/v1"}}}
                                  "telegram-1"
                                  :opencrabs
                                  {})
          kb (get-in menu [:keyboard :inline_keyboard])]
      (is (str/includes? (:text menu) "1 available"))
      (is (= 1 (count kb)) "one model, one row, no navigation")
      (is (= "✓ deepseek-v4.1-flash" (:text (first (first kb))))))))

(deftest page-menu-pages-and-filters-a-large-catalogue
  (picker/clear-rendered!)
  (with-redefs [commands/advertised-model-ids (fn [_ _]
                                                (mapv #(str "vendor/model-" %) (range 45)))]
    (let [cfg {:provider :infered-router :model "vendor/model-0"
               :providers {:infered-router {:base-url "https://router.test/v1"}}}
          page0 (picker/model-menu cfg "telegram-1" :infered-router {})
          page2 (picker/model-menu cfg "telegram-1" :infered-router {:page 2})
          rows0 (get-in page0 [:keyboard :inline_keyboard])
          rows2 (get-in page2 [:keyboard :inline_keyboard])
          nav0 (last rows0)]
      (is (= 21 (count rows0)) "20 model rows plus the navigation row")
      (is (= ["1/3"] (mapv :text (filter #(= "noop" (:callback_data %)) nav0))))
      (is (= "Next ▶" (:text (last nav0))))
      (is (= "mp:1|infered-router" (:callback_data (last nav0))))
      (is (= "3/3" (:text (first (filter #(= "noop" (:callback_data %)) (last rows2))))))
      (is (= "◀ Prev" (:text (first (last rows2)))))
      (is (= 6 (count rows2)) "5 models on the last page plus nav")
      (is (str/includes? (:text page0) "Page 1/3"))
      (let [filtered (picker/model-menu cfg "telegram-1" :infered-router {:filter "MODEL-4"})]
        (is (= ["vendor/model-4" "vendor/model-40" "vendor/model-41" "vendor/model-42"
                "vendor/model-43" "vendor/model-44"]
               (:models filtered)))
        (is (str/includes? (:text filtered) "Filter: `model-4` — 6 of 45 match")))
      (let [miss (picker/model-menu cfg "telegram-1" :infered-router {:filter "nothing"})]
        (is (empty? (:models miss)))
        (is (str/includes? (:text miss) "No model matches"))))))

(deftest catalogue-seeds-from-config-then-appends-live
  (with-redefs [commands/advertised-model-ids
                (fn [_ _] ["deepseek-v4.1-flash" "gemini-3-pro"])]
    (is (= ["deepseek-v4.1-flash" "gemini-3-pro"]
           (picker/catalogue (config) :opencrabs "deepseek-v4.1-flash")))
    (is (= ["seed-1" "deepseek-v4.1-flash" "gemini-3-pro"]
           (picker/catalogue (assoc-in (config) [:providers :opencrabs :models] ["seed-1"])
                             :opencrabs
                             "deepseek-v4.1-flash"))
        "configured models lead, the live inventory fills in behind")
    (testing "the session's current model can be fronted when nothing precedes it"
      (is (= ["other/current" "auto" "deepseek-v4.1-flash" "gemini-3-pro"]
             (picker/catalogue (assoc (config) :provider/fallbacks [] :vision-chain [])
                               :infered-router
                               "other/current"))
          "an absent current model opens the list")
      (with-redefs [commands/advertised-model-ids (fn [_ _] nil)]
        (is (= ["infered/auto" "infered/vision" "auto"]
               (picker/catalogue (config) :infered-router "auto")))))))

(deftest command-menu-only-fires-for-the-picker-commands
  (with-redefs [commands/advertised-model-ids (fn [_ _] ["one" "two"])]
    (let [cfg (config)]
      (is (some? (picker/command-menu cfg "telegram-1" "/models")))
      (is (some? (:keyboard (picker/command-menu cfg "telegram-1" "/models"))))
      (is (nil? (:text (picker/command-menu cfg "telegram-1" "/models")))
          "bare /models keeps its own routing body; only the keyboard is added")
      (is (some? (picker/command-menu cfg "telegram-1" "/model")))
      (is (nil? (picker/command-menu cfg "telegram-1" "/models default a b")))
      (is (nil? (picker/command-menu cfg "telegram-1" "/models clear-fallback")))
      (is (nil? (picker/command-menu cfg "telegram-1" "/model a/b")))
      (is (nil? (picker/command-menu cfg "telegram-1" "/status")))
      (let [filtered (picker/command-menu cfg "telegram-1" "/models filter one")]
        (is (some? filtered))
        (is (= ["one"] (:models filtered)))
        (is (str/includes? (:text filtered) "Filter: `one`"))))))

;; ── taps ─────────────────────────────────────────────────────────────────────

(defn- tap
  [data & {:keys [user-id chat-id] :or {user-id 1608111860 chat-id 1608111860}}]
  {:callback_query {:id "cq-1"
                    :data data
                    :from {:id user-id}
                    :message {:message_id 42
                              :chat {:id chat-id :type "private"}}}})

(deftest handle-callback-answers-only-for-its-own-data
  (is (nil? (picker/handle-callback! (config) (tap "appr:abc")))
      "foreign callback data is left to the approval lane"))

(deftest handle-callback-refuses-an-unauthorized-clicker
  (let [answers (atom [])]
    (with-redefs [guard/callback-allowed? (constantly false)
                  delivery/answer-callback-query! (fn [_ _ text] (swap! answers conj text))]
      (is (true? (picker/handle-callback! (config) (tap "provider:opencrabs"))))
      (is (= ["Not authorized"] @answers)))))

(deftest handle-callback-authorizes-the-real-clicker-query
  ;; The guard takes the callback_query map, not the update envelope: passing
  ;; the envelope reads every actor as anonymous and refuses the owner.
  (let [answers (atom []) saved (atom [])]
    (with-redefs [commands/advertised-model-ids (constantly nil)
                  model/load-session-model (constantly nil)
                  model/save-session-model! (fn [& args] (swap! saved conj args))
                  delivery/answer-callback-query! (fn [_ _ text] (swap! answers conj text))
                  delivery/edit-message-text! (fn [& _] nil)]
      (is (true? (picker/handle-callback!
                  (assoc (config) :telegram {:allowed-user-ids [1608111860]})
                  (tap "provider:opencrabs")))
          "an allowlisted clicker reaches the picker")
      (is (= 1 (count @saved)) "the one-model provider switches")
      (is (not-any? #(= "Not authorized" %) @answers)))))

(deftest provider-tap-edits-the-message-into-the-model-picker
  (picker/clear-rendered!)
  (let [answers (atom []) edits (atom [])]
    (with-redefs [guard/callback-allowed? (constantly true)
                  commands/advertised-model-ids (fn [_ _] ["deepseek-v4.1-flash" "gemini-3-pro"])
                  model/load-session-model (constantly nil)
                  delivery/answer-callback-query! (fn [_ _ text] (swap! answers conj text))
                  delivery/edit-message-text! (fn [_ chat-id msg-id text opts]
                                                (swap! edits conj {:chat-id chat-id :msg-id msg-id
                                                                   :text text :opts opts}))]
      (is (true? (picker/handle-callback! (config) (tap "provider:opencrabs"))))
      (is (= ["opencrabs models"] @answers))
      (let [e (first @edits)]
        (is (= 1608111860 (:chat-id e)))
        (is (= 42 (:msg-id e)))
        (is (str/includes? (:text e) "opencrabs models"))
        (is (= 2 (count (get-in e [:opts :reply-markup :inline_keyboard]))))
        (is (= "HTML" (get-in e [:opts :parse-mode])))))))

(deftest provider-with-one-model-switches-on-the-provider-tap
  (let [answers (atom []) saved (atom nil) edits (atom [])]
    (with-redefs [guard/callback-allowed? (constantly true)
                  commands/advertised-model-ids (fn [_ _] ["deepseek-v4.1-flash"])
                  model/load-session-model (constantly nil)
                  model/save-session-model! (fn [sid p m]
                                              (reset! saved {:session sid :provider p :model m}))
                  delivery/answer-callback-query! (fn [_ _ text] (swap! answers conj text))
                  delivery/edit-message-text! (fn [& args] (swap! edits conj args))]
      (is (true? (picker/handle-callback! (config) (tap "provider:opencrabs"))))
      (is (= {:session "telegram-1608111860" :provider :opencrabs :model "deepseek-v4.1-flash"}
             @saved))
      (is (= ["✅ opencrabs / deepseek-v4.1-flash"] @answers))
      (is (= 1 (count @edits)) "the message settles on the switch receipt")
      (is (nil? (get-in (first @edits) [4 :reply-markup])) "buttons clear"))))

(deftest model-tap-persists-for-this-session
  (let [answers (atom []) saved (atom nil) edits (atom [])]
    (with-redefs [guard/callback-allowed? (constantly true)
                  model/load-session-model (constantly nil)
                  model/save-session-model! (fn [sid p m]
                                              (reset! saved {:session sid :provider p :model m}))
                  delivery/answer-callback-query! (fn [_ _ text] (swap! answers conj text))
                  delivery/edit-message-text! (fn [& args] (swap! edits conj args))]
      (is (true? (picker/handle-callback!
                  (config)
                  (tap "model:opencrabs|deepseek-v4.1-flash"))))
      (is (= {:session "telegram-1608111860" :provider :opencrabs
              :model "deepseek-v4.1-flash"}
             @saved))
      (is (= ["✅ opencrabs / deepseek-v4.1-flash"] @answers))
      (is (str/includes? (nth (first @edits) 3) "Persisted for this session")))))

(deftest stale-index-button-is-refused-not-guessed
  (picker/clear-rendered!)
  (let [answers (atom []) saved (atom [])]
    (with-redefs [guard/callback-allowed? (constantly true)
                  model/load-session-model (constantly nil)
                  model/save-session-model! (fn [& args] (swap! saved conj args))
                  delivery/answer-callback-query! (fn [_ _ text] (swap! answers conj text))]
      (is (true? (picker/handle-callback! (config) (tap "model:opencrabs|#2"))))
      (is (empty? @saved) "nothing is selected from a stale position")
      (is (= ["That button is stale — send /models again."] @answers)))))

(deftest page-tap-re-renders-the-same-page
  (picker/clear-rendered!)
  (let [edits (atom []) answers (atom [])]
    (with-redefs [guard/callback-allowed? (constantly true)
                  commands/advertised-model-ids (fn [_ _]
                                                  (mapv #(str "vendor/model-" %) (range 45)))
                  model/load-session-model (constantly nil)
                  delivery/answer-callback-query! (fn [_ _ text] (swap! answers conj text))
                  delivery/edit-message-text! (fn [_ _ _ text opts]
                                                (swap! edits conj {:text text :opts opts}))]
      (is (true? (picker/handle-callback! (config) (tap "mp:1|infered-router"))))
      (is (= ["Page updated"] @answers))
      (let [e (first @edits)]
        (is (str/includes? (:text e) "48 available"))
        (is (str/includes? (:text e) "Page 2/3"))))))

(deftest noop-button-just-acks
  (let [answers (atom []) edits (atom [])]
    (with-redefs [guard/callback-allowed? (constantly true)
                  delivery/answer-callback-query! (fn [_ _ text] (swap! answers conj text))
                  delivery/edit-message-text! (fn [& args] (swap! edits conj args))]
      (is (true? (picker/handle-callback! (config) (tap "noop"))))
      (is (= ["Page indicator"] @answers))
      (is (empty? @edits)))))
