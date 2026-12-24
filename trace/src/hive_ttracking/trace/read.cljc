(ns hive-ttracking.trace.read
  "Reading spans: which traces there are, one trace as a tree or as text,
   what is worth a look, and the metrics that follow from spans. Pure over a
   collection of spans.

   Orphan    a span whose parent was not collected (it lives in an app the
             reader did not reach). It still belongs to its trace.
   Finding   a span worth a look: an error, a failed request, a slow span, an
             error with no cause."
  (:require [clojure.string :as str]
            [hive-ttracking.trace.span :as span]
            [malli.core :as m]))

(defn by-trace
  "Map of trace id to that trace's spans, oldest first."
  [spans]
  (update-vals (group-by :trace-id spans) (comp vec span/chronological)))

(defn tree
  "The spans of ONE trace as a forest: each node is the span with
   :children (oldest first). A span whose parent is not among `spans`
   becomes a root marked :orphan? true."
  [spans]
  (let [spans    (span/chronological spans)
        ids      (set (map :span-id spans))
        children (group-by :parent-id spans)
        build    (fn build [s]
                   (assoc s :children (mapv build (get children (:span-id s)))))]
    (into []
          (comp (filter #(or (nil? (:parent-id %)) (not (ids (:parent-id %)))))
                (map #(cond-> (build %) (:parent-id %) (assoc :orphan? true))))
          spans)))

(defn summary
  "What a reader needs to pick a trace out of many: root name and type,
   when it began and ended, how many spans and errors, which apps and
   actors took part."
  [trace-id spans]
  (let [spans (span/chronological spans)
        roots (filter #(nil? (:parent-id %)) spans)
        root  (or (first roots) (first spans))
        end   (reduce max (map #(or (:end %) (:start %)) spans))]
    (cond-> {:trace-id trace-id
             :name     (:name root)
             :type     (:type root)
             :start    (:start (first spans))
             :end      end
             :ms       (- end (:start (first spans)))
             :spans    (count spans)
             :errors   (count (filter span/failed? spans))
             :types    (into (sorted-set) (keep :type) spans)}
      (some :actor spans)  (assoc :actors (into (sorted-set) (keep :actor) spans))
      (some :source spans) (assoc :apps (into (sorted-set) (keep (comp :target :source)) spans)))))

(defn summaries
  "One summary per trace in `spans`, oldest trace first."
  [spans]
  (->> (by-trace spans)
       (map (fn [[tid ss]] (summary tid ss)))
       (sort-by :start)
       vec))

(defn timeline
  "Every span in `spans`, oldest first, flattened from each trace's tree
   with :depth (0 for a root) and :t (milliseconds since the first span
   of all), so many traces read as one story through time. Children are
   dropped from the rows."
  [spans]
  (let [t0    (when (seq spans) (reduce min (map :start spans)))
        rows  (fn rows [depth node]
                (cons (-> node (dissoc :children) (assoc :depth depth :t (- (:start node) t0)))
                      (mapcat #(rows (inc depth) %) (:children node))))]
    (->> (vals (by-trace spans))
         (mapcat tree)
         (mapcat #(rows 0 %))
         (sort-by (juxt :t :depth (fn [r] (:seq r 0))))
         vec)))

(defn http-hints
  "The attributes of span `s` an outline line shows by default: the HTTP
   method, URL and status."
  [s]
  (let [a (:attrs s)]
    (cond-> []
      (:http.request.method a)       (conj (:http.request.method a))
      (:url.full a)                  (conj (:url.full a))
      (:http.response.status_code a) (conj (str "status=" (:http.response.status_code a))))))

(defn- label [s]
  (str (when (:type s) (str (namespace (:type s)) "/" (name (:type s)) " ")) (:name s)))

(defn- one-decimal [x]
  (str (/ (Math/round (* 10.0 (double x))) 10.0)))

(defn outline
  "The tree of one trace as indented text lines, one per span: offset from
   the trace start, duration, status, type and name, and the most telling
   attributes. What an agent reads first. opts: :hints, a fn of a span to
   the texts its line ends with (default `http-hints`); its error message
   follows them."
  ([spans] (outline spans {}))
  ([spans {:keys [hints] :or {hints http-hints}}]
   (let [t0   (when (seq spans) (reduce min (map :start spans)))
         tail (fn [s]
                (str/join " " (cond-> (vec (hints s))
                                (get-in s [:error :message])
                                (conj (str "error=" (pr-str (get-in s [:error :message])))))))
         line (fn line [depth s]
                (cons (str (apply str (repeat depth "  "))
                           "+" (one-decimal (- (:start s) t0)) "ms "
                           (one-decimal (span/duration s)) "ms "
                           (name (:status s :ok)) " "
                           (label s)
                           (when (:orphan? s) " (parent not collected)")
                           (let [t (tail s)] (when (seq t) (str "  " t))))
                      (mapcat #(line (inc depth) %) (:children s))))]
     (vec (mapcat #(line 0 %) (tree spans))))))

(def default-slow-ms
  "A span that takes longer than this is reported slow."
  300)

(defn- path-to
  "Names from the root of `s`'s trace down to `s`, from index `by-id`. A
   cycle of parents ends the path."
  [by-id s]
  (loop [s s acc () seen #{}]
    (let [p (and (:parent-id s) (not (seen (:parent-id s))) (by-id (:parent-id s)))]
      (if p
        (recur p (cons (:name s) acc) (conj seen (:span-id s)))
        (vec (cons (:name s) acc))))))

(def ^:private uncaught #{:error/uncaught :error/unhandled-rejection})

(defn- finding-of
  "The finding kind span `s` is, given `slow-ms`, or nil."
  [s slow-ms]
  (let [status (get-in s [:attrs :http.response.status_code])]
    (cond
      (and (uncaught (:type s)) (nil? (:parent-id s))) :error-without-cause
      (or (uncaught (:type s)) (= :console/error (:type s))) :error
      (and (number? status) (>= status 500)) :http-server-error
      (and (number? status) (>= status 400)) :http-client-error
      (span/failed? s)                       :failed
      (> (span/duration s) slow-ms)          :slow)))

(defn findings
  "Spans worth a look in `spans`, oldest first: each is {:finding :span
   :path} where :path names the chain of causes from the trace root.
   opts: :slow-ms (default `default-slow-ms`)."
  ([spans] (findings spans {}))
  ([spans {:keys [slow-ms]}]
   (let [slow-ms (or slow-ms default-slow-ms)
         by-id   (into {} (map (juxt :span-id identity)) spans)]
     (into []
           (keep (fn [s]
                   (when-let [f (finding-of s slow-ms)]
                     {:finding  f
                      :trace-id (:trace-id s)
                      :span     (dissoc s :children)
                      :path     (path-to by-id s)})))
           (span/chronological spans)))))

(defn- quantile
  "The `q` quantile (0..1) of sorted numbers `xs`, nearest rank."
  [xs q]
  (when (seq xs)
    (nth xs (min (dec (count xs)) (int (Math/floor (* q (count xs))))))))

(defn metrics
  "Span-derived metrics, one row per span type and name: count, errors,
   error rate and duration (milliseconds) min / p50 / p95 / max. The RED
   view (rate, errors, duration) of what the run did, highest count first."
  [spans]
  (->> (group-by (juxt :type :name) spans)
       (map (fn [[[type nm] ss]]
              (let [ds (vec (sort (map span/duration ss)))
                    n  (count ss)
                    e  (count (filter span/failed? ss))]
                {:type type :name nm :count n :errors e
                 :error-rate (if (pos? n) (/ (double e) n) 0.0)
                 :ms {:min (first ds) :p50 (quantile ds 0.5) :p95 (quantile ds 0.95) :max (peek ds)}})))
       (sort-by (juxt (comp - :count) :name))
       vec))

(def ^:private Spans [:sequential :map])

(m/=> by-trace [:=> [:cat Spans] [:map-of :any [:vector :map]]])
(m/=> tree [:=> [:cat Spans] [:vector :map]])
(m/=> summary [:=> [:cat :any [:sequential {:min 1} :map]] :map])
(m/=> summaries [:=> [:cat Spans] [:vector :map]])
(m/=> timeline [:=> [:cat Spans] [:vector :map]])
(m/=> http-hints [:=> [:cat :map] [:vector :any]])
(m/=> outline [:function
               [:=> [:cat Spans] [:vector :string]]
               [:=> [:cat Spans [:map [:hints {:optional true} ifn?]]] [:vector :string]]])
(m/=> findings [:function
                [:=> [:cat Spans] [:vector :map]]
                [:=> [:cat Spans [:map [:slow-ms {:optional true} [:maybe number?]]]] [:vector :map]]])
(m/=> metrics [:=> [:cat Spans] [:vector :map]])
