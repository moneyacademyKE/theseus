(ns bb-agent.tool.file
  (:require [bb-agent.aci :as aci]
            [bb-agent.session :as session]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.file-edit :as edit]
            [bb-agent.tool.file-io :as fio]
            [bb-agent.tool.file-search :as search]
            [bb-agent.tool.read-args :as read-args]
            [clojure.string :as str]))

(def clear-search-text-cache! search/clear-search-text-cache!)
(def search-text-cache-stats search/search-text-cache-stats)
(def evict-search-text-cache! search/evict-search-text-cache!)

(def syntax-check-content fio/syntax-check-content)
(def content-sha256 fio/content-sha256)
(def mark-fully-read! fio/mark-fully-read!)
(def was-fully-read? fio/was-fully-read?)
(def externally-modified? fio/externally-modified?)

(def ^:private max-session-turns-slice 10)
(def ^:private max-session-turns-chars 20000)

(defn- read-session-turns! [{:keys [from to query] :session/keys [id]}]
  (let [index (fn [v] (cond (integer? v) (parse-long (str v))
                            (string? v) (parse-long (str/trim v))))
        search? (some? query)
        from-n (if (and search? (nil? from)) 0 (index from))
        to-n (index to)]
    (cond
      (str/blank? (str (or id "")))
      (common/error-result "read_session_turns"
                           "read_session_turns requires an active session"
                           {:executed? false})

      (and search? (or (not (string? query)) (str/blank? query)))
      (common/error-result "read_session_turns" "query must be a non-blank string"
                           {:executed? false})

      (or (nil? from-n) (neg? from-n)
          (if (nil? to-n) (or (not search?) (some? to)) (< to-n from-n)))
      (common/error-result "read_session_turns"
                           "from and to must be non-negative integers with from <= to"
                           {:executed? false})

      :else
      (let [capped-to (when-not search?
                        (min to-n (+' from-n (dec max-session-turns-slice))))
            {:keys [turns next-from]} (if search?
                                       (session/search-turns id query from-n to-n max-session-turns-slice)
                                       {:turns (session/load-turn-range id from-n capped-to)})
            indexes (when search? (mapv :turn/index turns))
            rendered (str/join
                      "\n\n"
                      (map (fn [{:keys [turn/index user/input assistant/final]}]
                             (str "[Turn " index "]\n"
                                  "User: " (or input "") "\n"
                                  "Assistant: " (or final "")))
                           turns))
            header (when search?
                     (str (if (seq indexes) (str "Matching turns: " (str/join ", " indexes))
                              "No matching turns.")
                          (when next-from (str ". Repeat query with from=" next-from " to continue."))
                          (when (seq indexes) "\n\n")))
            {:keys [text truncated? offload-path]}
            (aci/bounded-with-offload!
             rendered
             (- max-session-turns-chars (count header))
             {:session-id id
              :tag "session_turns"
              :label "[truncated]"
              :strict-cap? search?})]
        (common/ok-result "read_session_turns"
                          (cond-> {:from from-n
                                   :to (if search? to-n capped-to)
                                   :count (count turns)
                                   :output (str header text)}
                            search? (assoc :matches indexes)
                            next-from (assoc :next-from next-from)
                            truncated? (assoc :truncated? true)
                            offload-path (assoc :offload/path offload-path)))))))

(defn read-file-guarded!
  "read_file with an unknown-argument guard in front of it.

   read-file! destructures known keys and drops the rest, so a mis-keyed
   bound (:start-line for :start_line) silently widens a bounded read into a
   whole-file read. Rejecting the unknown key is the only way a bounded read
   can never degrade: an arg the handler does not read is an arg the caller
   believes was honoured."
  [args]
  (or (read-args/guard args)
      (read-args/guard-batch args)
      (fio/read-file! args)))

(def handlers
  {"read_file" read-file-guarded!
   "write_file" fio/write-file!
   "edit_file" edit/edit-file!
   "search" search/search!
   "list_files" search/list-files!
   "read_session_turns" read-session-turns!})
