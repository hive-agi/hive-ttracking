(ns hive-ttracking.trace.port
  "The ports of the trace module, and the answer their methods give.

   Answer   {:ok v}, or {:error {:type :message :data}} for a refusal. The
            :type is a keyword named :export/*. A port answers; it never
            throws."
  (:require [malli.core :as m]))

(def Answer
  [:or
   [:map [:ok :any]]
   [:map [:error [:map [:type :keyword] [:message :string]]]]])

(defn ok [v] {:ok v})

(defn refusal
  "A refusal of `type` with a `message` for the reader, and optional `data`."
  ([type message] {:error {:type type :message message}})
  ([type message data] (assoc-in (refusal type message) [:error :data] data)))

(defn ok? [a] (contains? a :ok))

(defprotocol ISpanExporter
  "Hands spans (hive-ttracking.trace.span/Span) to a telemetry backend: an
   OpenTelemetry collector, a file, a test double. One method, so every
   provider can stand in for every other."
  (-export! [exporter spans]
    "Deliver `spans` (a batch, oldest first). Answers Ok of the number
     delivered, or a refusal typed :export/* when the backend refused them or
     could not be reached."))

(defprotocol IBuffered
  "An exporter that holds spans and delivers them later."
  (-flush! [exporter timeout-ms]
    "Deliver every span accepted so far. Ok when that happened within
     `timeout-ms`, else a refusal :export/timeout.")
  (-close! [exporter timeout-ms]
    "Deliver what is held, then stop. No span is accepted afterwards.")
  (-status [exporter]
    "What it holds and how the spans before fared: {:held :accepted :dropped
     :exported :failed :last-error}."))

(m/=> ok [:=> [:cat :any] Answer])
(m/=> refusal [:function
               [:=> [:cat :keyword :string] Answer]
               [:=> [:cat :keyword :string :any] Answer]])
(m/=> ok? [:=> [:cat Answer] :boolean])
