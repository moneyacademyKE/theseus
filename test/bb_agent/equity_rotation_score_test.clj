(ns bb-agent.equity-rotation-score-test
  "A board that never gets marked to market is a horoscope with better
  typography. These tests pin the loop: every published call gets priced, the
  autopsy is derived from stored facts, and a weight only moves when the sample
  earns it. Everything under test is pure, so this gate runs without the wire."
  (:refer-clojure :exclude [comp])
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [babashka.fs :as fs]
            [bb-agent.equity-rotation-score :as s]))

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
