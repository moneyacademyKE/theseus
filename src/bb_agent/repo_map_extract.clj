(ns bb-agent.repo-map-extract
  "Pure multi-language source extractors: symbols, namespace, dependencies.

   Split out of bb-agent.repo-map (bd-2a7d) so both modules stay under the
   500 LOC ceiling. These are the reference implementations the native Blood
   FFI extractor (bb-agent.blood-repo-symbols) is checked against."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(defn ext-of
  "Lower-cased file extension of `path`, or nil."
  [path]
  (some-> (fs/extension path) str/lower-case))

(defn extract-symbols-clj
  "Pure-Clojure reference extractor for structural symbol descriptors."
  [path content]
  (let [ext (ext-of path)
        lines (str/split-lines (str (or content "")))]
    (->> lines
         (map-indexed
          (fn [i line]
            (let [ln (inc i)]
              (cond
                (#{"clj" "cljc" "cljs" "bb"} ext)
                (condp re-find line
                  #"^\s*\((defn-|defn|defmacro|defprotocol|defrecord|defmulti)\s+([^\s\[\(]+)"
                  :>> (fn [[_ kind sym]]
                        {:kind (keyword kind) :name sym :line ln :public? (not= kind "defn-")})
                  nil)

                (#{"js" "mjs" "ts" "tsx"} ext)
                (condp re-find line
                  #"^\s*export\s+(?:async\s+)?function\s+([A-Za-z0-9_$]+)"
                  :>> (fn [[_ sym]] {:kind :fn :name sym :line ln :public? true})
                  #"^\s*export\s+(?:const|let|var)\s+([A-Za-z0-9_$]+)"
                  :>> (fn [[_ sym]] {:kind :const :name sym :line ln :public? true})
                  #"^\s*(?:export\s+)?class\s+([A-Za-z0-9_$]+)"
                  :>> (fn [[_ sym]] {:kind :class :name sym :line ln :public? true})
                  #"^\s*(?:export\s+)?(interface|type|enum)\s+([A-Za-z0-9_$]+)"
                  :>> (fn [[_ k sym]] {:kind (keyword k) :name sym :line ln :public? true})
                  nil)

                (= "rs" ext)
                (condp re-find line
                  #"^\s*(?:pub\s+)?(?:async\s+)?fn\s+([A-Za-z0-9_]+)"
                  :>> (fn [[_ sym]] {:kind :fn :name sym :line ln :public? (str/includes? line "pub ")})
                  #"^\s*(?:pub\s+)?(struct|enum|trait)\s+([A-Za-z0-9_]+)"
                  :>> (fn [[_ k sym]] {:kind (keyword k) :name sym :line ln :public? (str/includes? line "pub ")})
                  nil)

                (= "go" ext)
                (condp re-find line
                  #"^\s*func\s+(?:\([^)]*\)\s+)?([A-Za-z0-9_]+)"
                  :>> (fn [[_ sym]] {:kind :fn :name sym :line ln :public? (Character/isUpperCase (.charAt ^String sym 0))})
                  #"^\s*type\s+([A-Za-z0-9_]+)\s+(struct|interface)"
                  :>> (fn [[_ sym k]] {:kind (keyword k) :name sym :line ln :public? true})
                  nil)

                (= "py" ext)
                (condp re-find line
                  #"^\s*class\s+([A-Za-z0-9_]+)"
                  :>> (fn [[_ sym]] {:kind :class :name sym :line ln :public? (not (str/starts-with? sym "_"))})
                  #"^\s*(?:async\s+)?def\s+([A-Za-z0-9_]+)"
                  :>> (fn [[_ sym]] {:kind :fn :name sym :line ln :public? (not (str/starts-with? sym "_"))})
                  nil)

                (= "sh" ext)
                (when-let [[_ sym] (re-find #"^\s*(?:function\s+)?([A-Za-z0-9_-]+)\s*\(\)" line)]
                  {:kind :fn :name sym :line ln :public? true})

                (= "md" ext)
                (when-let [[_ hashes title] (re-find #"^(#{1,3})\s+(.+?)\s*$" line)]
                  {:kind (keyword (str "h" (count hashes))) :name title :line ln :public? true})

                :else nil))))
         (remove nil?)
         vec)))

