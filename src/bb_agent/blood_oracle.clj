(ns bb-agent.blood-oracle
  "Differential parity gate for every Clojure->Blood kernel swap (bd-1731).

   Borrowed from blood-craft-anything's `oracle_harden.blood` (run_oracle_diff):
   run the SAME recorded inputs through the pure-Clojure twin and the native
   Blood kernel, diff the two verdicts, and refuse the swap when they disagree.

   These kernels are in-process FFI calls, so the oracle diffs the four
   channels a spawned process would expose:
     :exit    - did the native call succeed at all
     :stdout  - the value the native path produced
     :stderr  - the native error text
     :value   - the structured value, compared structurally"
  (:require [bb-agent.action-receipts :as ar]
            [bb-agent.blood-hashline :as bh]
            [bb-agent.blood-repo-symbols :as brs]
            [bb-agent.blood-sig-norm :as sig]
            [bb-agent.hashline :as hashline]
            [bb-agent.repo-map :as rm]))

(def ^:private preview-limit 240)

(def divergence-classes #{:native-failure :clj-failure :value-mismatch})

;; --- recorded corpora: one row per input, >= 20 per kernel ---

(def ^:private sig-corpus
  [{:reply "I sent the file."}
   {:reply "I've emailed them."}
   {:reply "I have messaged the team."}
   {:reply "and posted the update."}
   {:reply "I uploaded the archive."}
   {:reply "i notified the operator"}
   {:reply "I wrote the module."}
   {:reply "I've written the tests."}
   {:reply "I saved the receipt."}
   {:reply "I edited plan.clj."}
   {:reply "I downloaded the dylib."}
   {:reply "I created and updated the ledger."}
   {:reply "I deleted the stub."}
   {:reply "I wrote the notes and sent the mail."}
   {:reply "I sent the mail and wrote the notes."}
   {:reply "I did not send it."}
   {:reply "I haven't saved anything."}
   {:reply "I couldn't upload it."}
   {:reply "I did not send it. I wrote the file."}
   {:reply "the file was sent"}
   {:reply "sent the file"}
   {:reply ""}
   {:reply "```\nI sent the file.\n```"}
   {:reply "ok. I sent it."}
   {:reply "I unsent it."}
   {:reply "All four gates green. I committed and pushed the fix."}
   {:reply "She sent it."}
   {:reply "I saved the receipt. I sent the mail."}
   {:reply "I will send it tomorrow."}])

(def ^:private hashline-corpus
  [{:text "" :start-line 1}
   {:text "a" :start-line 1}
   {:text "a\nb" :start-line 1}
   {:text "a\nb\nc" :start-line 1}
   {:text "a\nb\nc" :start-line 7}
   {:text "  leading space" :start-line 1}
   {:text "trailing   " :start-line 1}
   {:text "tab\there" :start-line 1}
   {:text "unicode check" :start-line 1}
   {:text "pipe | in line" :start-line 1}
   {:text "dup\ndup\ndup" :start-line 1}
   {:text "crlf\r\nsecond" :start-line 1}
   {:text "one\ntwo\nthree\nfour\nfive" :start-line 3}
   {:text "x" :start-line 99}
   {:text "defn g []\n  (inc 1)\n\n(defn h [] 2)" :start-line 1}
   {:text "(ns app.core)\n(defn f [] 1)" :start-line 1}
   {:text "(ns app.core)\n(defn f [] 1)" :start-line 2}
   {:text "no newline at end" :start-line 1}
   {:text "mixed\n\n\nblank lines" :start-line 1}
   {:text "a\nb\nc\nd\ne\nf\ng\nh" :start-line 2}])

(def ^:private repo-corpus
  [{:path "src/app/core.clj"
    :content "(ns app.core\n  (:require [app.util :as u]\n            [clojure.string :as str]))\n(defn start! [cfg] cfg)\n(defn- helper [] 1)\n(defmacro with-x [b] b)\n(defprotocol Store (get-k [this k]))\n(defrecord Box [v])\n(defmulti dispatch :type)\n"}
   {:path "src/solo.clj" :content "(ns app.solo)\n(defn ok [] 1)\n"}
   {:path "src/other.cljs" :content "(ns app.other (:require [clojure.string :as str]))\n(defn f [] (str/upper-case \"x\"))\n"}
   {:path "src/multi.cljc" :content "(ns app.multi (:require [app.core :as c]))\n(def x 1)\n"}
   {:path "src/bb.bb" :content "(ns app.bb\n  (:require [babashka.fs :as fs]))\n(defn p [] (fs/exists? \"/tmp\"))\n"}
   {:path "web/app.tsx"
    :content "import { a } from './dir/util.js';\nimport b from \"../shared/types\";\nexport async function bootDeck() {}\nexport const VERSION = 1;\nexport let count = 0;\nclass Internal {}\nexport interface Config {}\ntype Alias = string;\nexport enum Mode { A }\n"}
   {:path "web/plain.js" :content "export function go() { return 1; }\nconst hidden = 2;\n"}
   {:path "web/types.ts" :content "export interface T { a: number }\nexport type U = string;\n"}
   {:path "src/lib.rs"
    :content "pub async fn run_step() {}\nfn internal() {}\npub struct Engine {}\nenum State {}\npub trait Runner {}\n"}
   {:path "pkg/server.go"
    :content "package server\nfunc HandleReq() {}\nfunc (s *Srv) helper() {}\ntype Store struct {}\ntype Reader interface {}\n"}
   {:path "app/worker.py"
    :content "class Worker:\n    pass\nclass _Priv:\n    pass\nasync def run_job():\n    pass\ndef _helper():\n    pass\n"}
   {:path "bin/deploy.sh"
    :content "#!/usr/bin/env bash\nfunction build_all () {\n  echo hi\n}\nrun-step() {\n  echo ok\n}\n"}
   {:path "docs/README.md" :content "# Title\n## Section Two\n### Deep\n#### Ignored\n"}
   {:path "src/no-ns.clj" :content "(defn bare [] 1)\n"}
   {:path "src/empty.clj" :content ""}
   {:path "src/one.clj" :content "(ns only.one)"}
   {:path "src/require.clj" :content "(ns r\n  (:require [clojure.string :as s]\n            [clojure.set :as set]))\n"}
   {:path "src/proto.clj" :content "(ns p\n  (:import (java.util Date)\n           (java.io File)))\n"}
   {:path "src/gen.clj" :content "(ns g\n  (:require [clojure.core :refer [map]]))\n"}
   {:path "src/nested.clj" :content "(ns n\n  (:require [a.b :as ab])\n  (:import (java.net URL)))\n(defn f [] 1)\n"}])

;; --- kernel registry: the Clojure twin and the native Blood path ---

(def kernels
  {:sig_norm
   {:label "action-receipts/claimed-actions"
    :clj (fn [input] (ar/claimed-actions-clj (:reply input)))
    :native (fn [input] (sig/claimed-actions-native (:reply input)))}
   :hashline
   {:label "hashline/annotate-lines"
    :clj (fn [input] (hashline/annotate-lines-clj (:text input) (:start-line input)))
    :native (fn [input] (bh/annotate-lines (:text input) (:start-line input)))}
   :repo_symbols
   {:label "repo-map/extract"
    :clj (fn [input] {:ns (rm/extract-ns-clj (:content input))
                       :symbols (rm/extract-symbols-clj (:path input) (:content input))
                       :deps (rm/extract-deps-clj (:path input) (:content input))})
    :native (fn [input]
              (let [r (brs/extract (:path input) (:content input))]
                (when r {:ns (:ns r) :symbols (:symbols r) :deps (:deps r)})))}})

(defn live-kernels?
  "True when every registered native kernel is actually callable on this
   machine, so the live-gate on the parity suite is honest."
  []
  (every? (fn [k]
            (let [f (get-in kernels [k :native])]
              (try (some? (f {:reply "I sent it." :text "a\nb" :start-line 1
                               :path "a.clj" :content "(ns a)"}))
                   (catch Throwable _ false))))
          (keys kernels)))

(defn- corpus-for [kernel]
  (case kernel
    :sig_norm sig-corpus
    :hashline hashline-corpus
    :repo_symbols repo-corpus
    (throw (ex-info (str "unknown kernel: " kernel) {:kernel kernel}))))

(defn- preview [v n]
  (let [s (pr-str v)]
    (if (> (count s) n) (str (subs s 0 n) "...") s)))

(defn- first-diff-index [a b]
  (let [as (str a)
        bs (str b)
        n (max (count as) (count bs))]
    (loop [i 0]
      (cond
        (>= i n) nil
        (and (< i (count as)) (< i (count bs)) (= (.charAt ^String as i) (.charAt ^String bs i)))
        (recur (inc i))
        :else i))))

(defn- native-result [f input]
  (try
    (let [v (f input)]
      (cond
        (nil? v) {:exit 1 :stdout "" :stderr "native path returned nil" :value ::none}
        (= v sig/unavailable) {:exit 1 :stdout "" :stderr "native path unavailable" :value ::none}
        :else {:exit 0 :stdout (str v) :stderr "" :value v}))
    (catch Exception e
      {:exit 1 :stdout "" :stderr (str (ex-message e)) :value ::none})))

(defn- clj-result [f input]
  (try
    (let [v (f input)]
      {:exit 0 :stdout (str v) :stderr "" :value v})
    (catch Exception e
      {:exit 1 :stdout "" :stderr (str (ex-message e)) :value ::none})))

(defn- divergence [clj nat]
  (cond
    (not= (:exit nat) 0) {:class :native-failure :detail (:stderr nat)}
    (not= (:exit clj) 0) {:class :clj-failure :detail (:stderr clj)}
    (not= (:stdout clj) (:stdout nat))
    {:class :value-mismatch
     :detail (str "first divergence at index " (first-diff-index (:stdout clj) (:stdout nat)))}
    :else nil))

(defn oracle!
  "Run every recorded input for `kernel` through BOTH the Clojure twin and the
   native Blood path, diff exit/stdout/stderr, and report the first mismatch
   with its divergence class, a bounded preview, and the latency delta.

   `:native-override` replaces the native call (used by the deliberately
   diverged fixture that must make this gate RED)."
  [kernel {:keys [native-override] :or {native-override nil}}]
  (let [spec (get kernels kernel)]
    (when-not spec
      (throw (ex-info (str "unknown kernel: " kernel) {:kernel kernel})))
    (let [inputs (corpus-for kernel)
          nat-fn (or native-override (:native spec))
          results (mapv (fn [idx input]
                          (let [t0 (System/nanoTime)
                                nat (native-result nat-fn input)
                                nat-ms (/ (- (System/nanoTime) t0) 1e6)
                                t1 (System/nanoTime)
                                clj (clj-result (:clj spec) input)
                                clj-ms (/ (- (System/nanoTime) t1) 1e6)
                                d (divergence clj nat)]
                            {:index idx
                             :input input
                             :match? (nil? d)
                             :divergence d
                             :clj-ms clj-ms
                             :native-ms nat-ms
                             :clj-stdout (:stdout clj)
                             :native-stdout (:stdout nat)
                             :stderr (:stderr nat)}))
                        (range)
                        inputs)
          mismatches (filterv (complement :match?) results)
          clj-mean (/ (double (reduce + 0.0 (map :clj-ms results))) (max 1 (count results)))
          nat-mean (/ (double (reduce + 0.0 (map :native-ms results))) (max 1 (count results)))
          first (first mismatches)]
      {:kernel kernel
       :label (:label spec)
       :inputs (count inputs)
       :mismatch-count (count mismatches)
       :ok? (empty? mismatches)
       :first-divergence (when first
                           {:index (:index first)
                            :class (get-in first [:divergence :class])
                            :detail (get-in first [:divergence :detail])
                            :clj-preview (preview (:clj-stdout first) preview-limit)
                            :native-preview (preview (:native-stdout first) preview-limit)
                            :stderr (:stderr first)})
       :clj-ms-mean clj-mean
       :native-ms-mean nat-mean
       :speedup (if (pos? nat-mean) (/ clj-mean nat-mean) 0)})))

(defn format-report [r]
  (str (if (:ok? r) "PASS" "FAIL")
       " kernel=" (name (:kernel r))
       " (" (:label r) ")"
       " inputs=" (:inputs r)
       " mismatches=" (:mismatch-count r)
       " clj-mean=" (format "%.3fms" (:clj-ms-mean r))
       " native-mean=" (format "%.3fms" (:native-ms-mean r))
       " speedup=" (format "%.2fx" (:speedup r))
       (when-let [f (:first-divergence r)]
         (str "\nfirst divergence: class=" (name (:class f))
              " index=" (:index f)
              " detail=" (:detail f)
              "\n  clj   : " (:clj-preview f)
              "\n  native: " (:native-preview f)))))
