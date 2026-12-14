(ns bb-agent.equity-rotation-score-test
  "A board that never gets marked to market is a horoscope with better
  typography. These tests pin the loop: every published call gets priced, the
  autopsy is derived from stored facts, and a weight only moves when the sample
  earns it. Everything under test is pure, so this gate runs without the wire."
  (:refer-clojure :exclude [comp])
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.equity-rotation-score :as s]
            [bb-agent.telegram-delivery :as delivery]))

(def board
  {:at "Sun 13 Dec 2026 20:29 EAT"
   :shorts [{:sym "NFLXUSDT" :entry 60.00}
            {:sym "SNXXUSDT" :entry 16.00}]
   :longs [{:sym "AAPLUSDT" :entry 340.00}]})

(def marks {"NFLXUSDT" 58.80    ; -2.00% -> short earns +2.00
            "SNXXUSDT" 16.32    ; +2.00% -> short loses 2.00
            "AAPLUSDT" 341.70}) ; +0.50% -> long earns +0.50

;; ------------------------------------------------------------------- pricing

(defn- approx [a b] (< (Math/abs (double (- a b))) 1e-9))

(deftest call-pnl-signs-the-side
  (is (= 2.0 (s/call-pnl {:side :short :entry 100.0} 98.0)))
  (is (= -2.0 (s/call-pnl {:side :short :entry 100.0} 102.0)))
  (is (= 2.0 (s/call-pnl {:side :long :entry 100.0} 102.0)))
  (testing "a long is the mirror of a short"
    (is (= (s/call-pnl {:side :long :entry 50.0} 51.0)
           (- (s/call-pnl {:side :short :entry 50.0} 51.0)))))
  (testing "no mark, no entry, or a zero entry is unpriceable, not zero"
    (is (nil? (s/call-pnl {:side :long :entry 100.0} nil)))
    (is (nil? (s/call-pnl {:side :long :entry nil} 100.0)))
    (is (nil? (s/call-pnl {:side :long :entry 0.0} 100.0)))))

;; ------------------------------------------------------------------- scoring

(deftest score-board-prices-every-call
  (let [{:keys [rows by-side net n]} (s/score-board {:board board :marks marks})]
    (is (= 3 n))
    (testing "NFLX fell so the short earned; SNXX rose so its short lost"
      (is (approx 2.0 (:pnl (first (filter #(= "NFLXUSDT" (:sym %)) rows)))))
      (is (approx -2.0 (:pnl (first (filter #(= "SNXXUSDT" (:sym %)) rows))))))
    (testing "the two short calls cancel exactly — that is the honest number"
      (is (< (Math/abs (double (get-in by-side [:short :mean]))) 1e-9)))
    (testing "net is the mean across calls, not a mean of side means"
      (is (approx net (/ (reduce + (map :pnl rows)) 3)))
      (is (approx net (/ 0.5 3))))))

(deftest score-board-refuses-to-invent-history
  (testing "no board means nothing to score"
    (is (nil? (s/score-board {:board nil :marks marks}))))
  (testing "a board with no priceable calls is also nothing"
    (is (nil? (s/score-board {:board board :marks {}}))))
  (testing "names missing from the marks are reported, not silently dropped"
    (let [r (s/score-board {:board board :marks {"NFLXUSDT" 58.80}})]
      (is (= 1 (:n r)))
      (is (= ["SNXXUSDT" "AAPLUSDT"] (:missing r))))))

;; ----------------------------------------------------------------- blindspot

(defn- comp [label ok?] {:label label :weight 1.0 :ok? ok?})

(def losing
  "Nine priced short calls: six carry 'covering' and lose 3%, three do not and
  gain 1%. Contrast exists, so 'covering' can be blamed."
  (let [calls (concat
               (for [i (range 6)]
                 {:sym (str "L" i "USDT") :entry 100.0
                  :components [(comp "extended" true) (comp "covering" true)]})
               (for [i (range 3)]
                 {:sym (str "W" i "USDT") :entry 100.0
                  :components [(comp "extended" true) (comp "covering" false)]}))
        mk (into {} (for [c calls]
                      [(:sym c) (if (str/starts-with? (:sym c) "L") 103.0 99.0)]))]
    (s/score-board {:board {:at "Sun 13 Dec 2026 20:29 EAT" :shorts calls :longs []}
                    :marks mk})))

(deftest blindspot-names-the-component-that-keeps-losing
  (let [bs (s/blindspot losing)]
    (is (= "covering" (:label bs)))
    (is (= 6 (:n-fired bs)))
    (is (< (Math/abs (double (- (:fired-mean bs) -3.0))) 1e-9))
    (is (< (Math/abs (double (- (:absent-mean bs) 1.0))) 1e-9))
    (testing "the blamed component did worse than its absence, not merely badly"
      (is (< (double (:fired-mean bs)) (double (:absent-mean bs)))))))

(deftest blindspot-refuses-to-blame-everything
  (testing "a component present in every call has no contrast"
    (let [calls (vec (for [i (range 9)]
                       {:sym (str "U" i "USDT") :entry 100.0
                        :components [(comp "always" true)]}))
          mk (into {} (map (fn [c] [(:sym c) 104.0]) calls))
          sc (s/score-board {:board {:at "t" :shorts calls :longs []} :marks mk})]
      (is (nil? (s/blindspot sc)))
      (is (empty? (:nudges (s/adapt-weights {"always" 1.5} sc))))
      (testing "so it blames the side instead of a condition"
        (is (re-find #"Every short call lost" (s/autopsy sc))))))
  (testing "one firing is a coincidence wearing a label"
    (let [calls (concat [{:sym "AUSDT" :entry 100.0
                          :components [(comp "rare" true)]}]
                        (for [i (range 8)]
                          {:sym (str "B" i "USDT") :entry 100.0
                           :components [(comp "common" true)]}))
          mk (into {} (map (fn [c] [(:sym c) 90.0]) calls))
          sc (s/score-board {:board {:at "t" :shorts calls :longs []} :marks mk})]
      (is (nil? (s/blindspot sc))))))

;; ------------------------------------------------------------------- autopsy

(deftest autopsy-is-one-line-of-fact
  (let [a (s/autopsy losing)]
    (is (string? a))
    (is (not (str/includes? a "\n")))
    (testing "it cites the board it scored, by timestamp"
      (is (re-find #"Sun 13 Dec 2026 20:29 EAT" a)))
    (testing "it names the blindspot rather than the weather"
      (is (re-find #"covering" a)))
    (testing "it carries the measured price, not an adjective"
      (is (re-find #"-\d+\.\d\d%" a)))))

(deftest autopsy-admits-a-thin-sample
  (let [rows (:rows losing)
        two (take 2 rows)
        sc (s/score-board {:board {:at "t"
                                  :shorts two
                                  :longs []}
                           :marks (into {} (map (fn [r] [(:sym r) (:mark r)]) two))})]
    (is (re-find #"Too few calls to blame a component" (s/autopsy sc)))
    (testing "but the magnitude is still reported, because it is a fact"
      (is (str/includes? (s/autopsy sc) "mean absolute 3.00%")))))

;; ---------------------------------------------------------------- adaptation

(deftest adaptation-moves-one-weight-and-bounds-it
  (let [{:keys [weights nudges basis]} (s/adapt-weights {"covering" 1.5} losing)]
    (is (< (Math/abs (double (- (get weights "covering") 1.35))) 1e-9))
    (is (= 1 (count nudges)))
    (is (= "covering" (:label (first nudges))))
    (is (re-find #"covering" basis))
    (testing "repeated adaptation cannot walk the weight past the floor"
      (is (>= (get-in (last (map (fn [_] (s/adapt-weights {"covering" 1.5} losing))
                                 (range 20)))
                       [:weights "covering"])
              s/weight-floor)))))

(deftest adaptation-refuses-a-thin-sample
  (let [{:keys [weights nudges basis]} (s/adapt-weights {"covering" 1.5} nil)]
    (is (= {"covering" 1.5} weights))
    (is (empty? nudges))
    (is (re-find #"floor" basis)))
  (testing "a board with nothing priced teaches nothing"
    (let [sc (s/score-board {:board board :marks {}})]
      (is (empty? (:nudges (s/adapt-weights {"covering" 1.5} sc)))))))

;; ------------------------------------------------------------------- weights

(deftest apply-weights-reweights-components
  (let [cs [{:label "extended" :weight 1.0 :ok? true}
            {:label "covering" :weight 1.0 :ok? true}
            {:label "crowded" :weight 1.0 :ok? false}]]
    (testing "an empty weight map leaves the nominal score alone"
      (is (< (Math/abs (double (- (s/score-of cs {}) (/ 200.0 3.0)))) 1e-9)))
    (testing "halving a component's weight halves its pull: 1.5 of 2.5 satisfied"
      (is (< (Math/abs (double (- (s/score-of cs {"covering" 0.5}) 60.0))) 1e-9)))
    (testing "a zero weight removes the component from the denominator too"
      (is (< (Math/abs (double (- (s/score-of cs {"covering" 0.0}) 50.0))) 1e-9)))))

;; -------------------------------------------------------------------- ledger

(deftest ledger-is-append-only-and-bounded
  (let [dir (fs/create-temp-dir)
        path (str (fs/path dir "calls.edn"))]
    (is (= [] (s/read-ledger path)))
    (s/record! path {:at "one" :shorts [] :longs []})
    (s/record! path {:at "two" :shorts [] :longs []})
    (is (= ["one" "two"] (map :at (s/read-ledger path))))
    (is (= "two" (:at (s/previous path))))
    (testing "the cap keeps the newest, not the first"
      (dotimes [i 30] (s/record! path {:at (str i) :shorts [] :longs []} 5))
      (let [led (s/read-ledger path)]
        (is (= 5 (count led)))
        (is (= "29" (:at (peek led))))))
    (testing "a corrupt ledger reads as empty rather than crashing the board"
      (spit path "{not edn")
      (is (= [] (s/read-ledger path))))))

(def day (* 24 60 60 1000))
(def minute-ms 60000)
(def origin 1797224400000)

(defn review-fn [sym & args]
  (apply (or (ns-resolve 'bb-agent.equity-rotation-score sym)
             (constantly ::not-implemented)) args))

(deftest exits-use-only-fresh-completed-trades-at-the-cutoff
  (let [cutoff (+ origin day)
        bar (fn [lag price trades]
              [nil nil nil nil price nil (- cutoff lag) nil trades])]
    (is (= 98.0 (review-fn 'cutoff-price cutoff
                           [(bar 1 "0" 5) (bar 2 "97" 0) (bar 3 "98" 2)
                            (bar -1 "120" 4) (bar 0 "121" 1) (bar 60000 "99" 3)])))
    (is (nil? (review-fn 'cutoff-price cutoff [(bar (inc (* 5 minute-ms)) "99" 5)])))))

(deftest maturity-uses-the-original-cutoff-not-the-run-time
  (let [p (assoc board :as-of-ms origin :weights {})
        later (assoc p :as-of-ms (+ origin (* 4 60 minute-ms)))
        cutoff (+ origin day)
        probes (atom [])
        price (fn [sym at] (swap! probes conj [sym at]) (marks sym))]
    (is (= [] (review-fn 'due-boards [board p later] (dec cutoff))))
    (is (= [p] (review-fn 'due-boards [board p later] cutoff)))
    (let [review (review-fn 'settle-board p price)]
      (is (= cutoff (:due-ms review)))
      (is (= (mapv #(vector % cutoff) ["NFLXUSDT" "SNXXUSDT" "AAPLUSDT"]) @probes))
      (is (= 3 (get-in review [:scored :n])))
      (is (= [later] (review-fn 'due-boards [p later {:reviews [review]}] (+ cutoff day)))))))

(deftest no-fake-zero-or-cross-side-contrast
  (let [sides (concat (repeat 4 {:side :short :pnl -2.0 :components [(comp "short rule" true)]})
                      (repeat 4 {:side :long :pnl 1.0 :components [(comp "long rule" true)]}))
        absent (repeat 4 {:side :short :pnl 1.0 :components [(comp "short rule" nil)]})]
    (is (nil? (s/blindspot {:n 8 :rows sides})))
    (is (nil? (s/blindspot {:n 8 :rows (concat (take 4 sides) absent)})))
    (is (nil? (s/call-pnl {:side :long :entry 100.0} ##NaN)))
    (is (= ["SNXXUSDT" "AAPLUSDT"]
           (:missing (s/score-board {:board (assoc-in board [:longs 0 :entry] 0.0)
                                    :marks (dissoc marks "SNXXUSDT")}))))))

(deftest learning-uses-complete-nonoverlapping-boards-from-this-policy
  (let [w {"covering" 1.5}
        make (fn [delta weights missing]
               {:as-of-ms (+ origin delta) :due-ms (+ origin delta day) :weights weights
                :scored (assoc losing :missing missing)})
        reviews [(make 0 w []) (make (* 4 60 minute-ms) w [])
                 (make day w ["DEADUSDT"]) (make (* 2 day) {} [])
                 (make (* 3 day) w [])]
        sample (review-fn 'learning-sample reviews w)]
    (is (= 18 (:n sample)))
    (is (= "covering" (get-in (s/adapt-weights w sample) [:nudges 0 :label])))
    (is (= 1.35 (get-in (s/adapt-weights {} (update losing :rows #(mapv (fn [r] (update r :components (fn [cs] (mapv (fn [c] (assoc c :weight 1.5)) cs)))) %))) [:nudges 0 :to])))
    (is (empty? (:nudges (s/adapt-weights {"covering" 1.35}
                                          (review-fn 'learning-sample reviews {"covering" 1.35})))))))

(deftest legacy-map-is-history-not-a-24h-prediction
  (let [path (str (fs/create-temp-file))]
    (try
      (spit path (pr-str board))
      (is (= board (s/previous path)))
      (is (= [] (review-fn 'due-boards (s/read-ledger path) (+ origin day))))
      (finally (fs/delete-if-exists path)))))

(deftest a-complete-receipt-is-the-only-publish-boundary
  (let [d (fs/create-temp-dir)
        path (str (fs/path d "boards.edn"))
        next-board {:at "new" :as-of-ms origin :weights {"rule" 0.9}
                    :snapshot {:at "new"} :reviews [{:as-of-ms (- origin day)}]}
        write! (fn [receipts] (review-fn 'record-published! path next-board receipts))]
    (try
      (s/record! path board)
      (doseq [receipts [[] [{:message-id 17} {:queued? true}]
                       [{:message-id 17} {:message-id 17}]]]
        (is (thrown? clojure.lang.ExceptionInfo (write! receipts)))
        (is (= [board] (s/read-ledger path))))
      (is (= (assoc next-board :message-ids [17 18])
             (write! [{:message-id 17} {:message-id 18}])))
      (is (= (:weights next-board) (:weights (s/previous path))))
      (is (= (:snapshot next-board) (:snapshot (s/previous path))))
      (finally (fs/delete-tree d)))))

(deftest board-replay-from-due-call-through-confirmed-topic-post
  (let [script (binding [*ns* (create-ns 'equity-rotation-script-test)]
                 (clojure.core/refer 'clojure.core)
                 (load-file "scripts/equity_perp_rotation.bb")
                 *ns*)
        v #(ns-resolve script %)
        dir (fs/create-temp-dir)
        ledger (str (fs/path dir "ledger.edn"))
        schedules (fs/path dir "state" "schedules.edn")
        target {:chat-id "-1001234" :thread-id "8"}
        job {:schedule/id "equity-rotation-4h" :schedule/deliver-to target}
        opened (- (System/currentTimeMillis) (* 2 day))
        prior (assoc board :at "original board" :as-of-ms opened :weights {})
        syms #{"AAPLUSDT" "NFLXUSDT" "SNXXUSDT" "EWYUSDT"}
        row (fn [sym] {:sym sym :last 100.0 :qv-24h 12000.0 :pct-14d 20.0
                       :pct-7d -2.0 :val 101.0 :vah 115.0 :taker 1.1})
        reads (atom [])
        sends (atom [])
        delivery-fails? (atom true)
        bindings {(v 'report-dir) (str dir)
                  (v 'ledger-file) ledger
                  (v 'load-weights) (constantly {})
                  (v 'read-snapshot) (constantly nil)
                  (v 'equity-symbols) (constantly syms)
                  (v 'screen-row) row
                  (v 'detail-row) row
                  (v 'pmap-bounded) mapv
                  (v 'price-at) (fn [sym cutoff]
                                  (swap! reads conj [sym cutoff]) (marks sym))
                  (v 'entry-quotes) (fn [names]
                                     (zipmap names (repeat {:price "100" :time (System/currentTimeMillis)})))
                  #'config/home (constantly (str dir))
                  #'config/load-config (constantly {:telegram {}})
                  #'delivery/send-or-enqueue!
                  (fn [& _] (throw (IllegalStateException. "untracked outbox delivery")))
                  #'delivery/send-message!
                  (fn [_ chat text opts]
                    (when @delivery-fails? (throw (ex-info "mock wire failure" {})))
                    (swap! sends conj [chat (:thread-id opts) text])
                    {:message-id (+ 100 (count @sends))})}]
    (try
      (s/record! ledger prior)
      (with-redefs-fn bindings
        (fn []
          (testing "unknown inputs are not false controls on either side"
            (doseq [f [(v 'short-components) (v 'long-components)]]
              (is (= [true true true true true] (mapv #(nil? (:ok? %)) (f {}))))))
          (let [preview (with-out-str ((v '-main) "--dry" "--send"))]
            (is (clojure.string/includes? preview "24h Autopsy (original board)"))
            (is (clojure.string/includes? preview "before fees, spread and funding"))
            (is (clojure.string/includes? preview "weights: held")))
          (is (= [prior] (s/read-ledger ledger)))
          (is (empty? @sends))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exactly one" ((v '-main) "--send")))
          (fs/create-dirs (fs/parent schedules))
          (spit (str schedules) (pr-str [job job]))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exactly one" ((v '-main) "--send")))
          (spit (str schedules) (pr-str [job]))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"mock wire failure"
                                (with-out-str ((v '-main) "--send"))))
          (is (= [prior] (s/read-ledger ledger)))
          (reset! delivery-fails? false)
          (with-out-str ((v '-main) "--send"))
          (let [{:keys [at as-of-ms due-ms snapshot reviews message-ids shorts longs]} (s/previous ledger)]
            (is (= #{(+ opened day)} (set (map second @reads))))
            (is (= 2 (count (s/read-ledger ledger))))
            (is (= (+ as-of-ms day) due-ms))
            (is (= at (:at snapshot)))
            (is (= [opened] (mapv :as-of-ms reviews)))
            (is (every? :entry-ms (concat shorts longs)))
            (is (= (count @sends) (count message-ids)))
            (is (seq message-ids))
            (is (every? (fn [[chat topic]] (= [(:chat-id target) (:thread-id target)]
                                               [(str chat) (str topic)])) @sends))
            (is (clojure.string/starts-with? (nth (first @sends) 2) "24h Autopsy (original board)"))
            (is (empty? (s/due-boards (s/read-ledger ledger) as-of-ms))))))
      (finally (fs/delete-tree dir)))))
