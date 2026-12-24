(ns hive-ttracking.trace.export.queued
  "A bounded queue in front of an exporter, so the thread that ends a span
   never waits for a collector.

   Spans wait in a queue of fixed size; one daemon thread sends them in
   batches. A span that finds the queue full is dropped and counted. A slow
   or dead collector therefore costs the queue, never the caller's time and
   never a thread per span.

   A daemon thread does not keep the JVM alive: close the exporter
   (hive-ttracking.trace.port/-close!) to deliver what it still holds."
  (:require [hive-ttracking.trace.port :as port]
            [malli.core :as m])
  (:import [java.util.concurrent ArrayBlockingQueue TimeUnit]))

(def defaults
  "Queue size, spans per batch, and the longest a span waits for company: the
   defaults of the OpenTelemetry batch span processor."
  {:capacity 2048 :batch 512 :interval-ms 5000})

(def ^:private nothing
  {:accepted 0 :dropped 0 :exported 0 :failed 0 :last-error nil})

(defn- send!
  "Export `spans` and count how they fared. Never throws."
  [exporter counts spans]
  (when (seq spans)
    (let [n (count spans)
          a (try (port/-export! exporter spans)
                 (catch Exception e
                   (port/refusal :export/threw (or (ex-message e) (str e)))))]
      (swap! counts #(if (port/ok? a)
                       (update % :exported + n)
                       (-> % (update :failed + n) (assoc :last-error (:error a))))))))

(defn- remaining-ns ^long [^long due] (max 0 (- due (System/nanoTime))))

(defn- work!
  "Take spans from `queue` until a :close signal: a batch goes out when it is
   full, when its first span has waited `interval-ms`, or on a signal."
  [^ArrayBlockingQueue queue send {:keys [batch interval-ms]}]
  (loop [held [] due nil]
    (let [x      (if due
                   (.poll queue (remaining-ns due) TimeUnit/NANOSECONDS)
                   (.take queue))
          signal (::signal x)]
      (cond
        signal     (do (send held)
                       (deliver (:done x) true)
                       (when-not (= :close signal) (recur [] nil)))
        (nil? x)   (do (send held) (recur [] nil))
        (= batch (inc (count held))) (do (send (conj held x)) (recur [] nil))
        :else      (recur (conj held x)
                          (or due (+ (System/nanoTime) (* 1000000 (long interval-ms)))))))))

(defn- signal!
  "Put `signal` in `queue` and wait until the worker reached it."
  [^ArrayBlockingQueue queue signal timeout-ms]
  (let [done (promise)]
    (if (and (.offer queue {::signal signal :done done} (long timeout-ms) TimeUnit/MILLISECONDS)
             (deref done timeout-ms false))
      (port/ok true)
      (port/refusal :export/timeout (str "spans still held after " timeout-ms " ms")))))

(defn queued
  "`exporter` behind a bounded queue: an ISpanExporter that is IBuffered.
   opts: `defaults`, and :name of its thread. The thread sees the dynamic
   bindings in force here.

   -export! answers Ok of the number of spans accepted, a refusal
   :export/queue-full when it accepted none, or :export/closed."
  ([exporter] (queued exporter {}))
  ([exporter opts]
   (let [{:keys [capacity] :as opts} (merge defaults opts)
         queue   (ArrayBlockingQueue. (int capacity))
         counts  (atom nothing)
         closed? (atom false)
         worker  (doto (Thread. ^Runnable (bound-fn* #(try (work! queue (partial send! exporter counts) opts)
                                                           (catch InterruptedException _stopped nil)))
                                (str (or (:name opts) "hive-ttracking-trace-export")))
                   (.setDaemon true)
                   (.start))]
     (reify
       port/ISpanExporter
       (-export! [_ spans]
         (if @closed?
           (port/refusal :export/closed "this exporter is closed")
           (let [taken (count (filterv #(.offer queue %) spans))
                 lost  (- (count spans) taken)]
             (swap! counts #(-> % (update :accepted + taken) (update :dropped + lost)))
             (if (and (zero? taken) (pos? lost))
               (port/refusal :export/queue-full (str "the queue of " capacity " spans is full") {:dropped lost})
               (port/ok taken)))))
       port/IBuffered
       (-flush! [_ timeout-ms]
         (if @closed? (port/ok true) (signal! queue :flush timeout-ms)))
       (-close! [_ timeout-ms]
         (if (compare-and-set! closed? false true)
           (let [a (signal! queue :close timeout-ms)]
             (when-not (port/ok? a) (.interrupt worker))
             a)
           (port/ok true)))
       (-status [_]
         (let [{:keys [accepted exported failed] :as now} @counts]
           (assoc now :held (max 0 (- accepted exported failed)))))))))

(def ^:private Opts
  [:map
   [:capacity {:optional true} [:int {:min 1}]]
   [:batch {:optional true} [:int {:min 1}]]
   [:interval-ms {:optional true} [:int {:min 1}]]
   [:name {:optional true} [:maybe :string]]])

(m/=> queued [:function
              [:=> [:cat :any] :any]
              [:=> [:cat :any Opts] :any]])
