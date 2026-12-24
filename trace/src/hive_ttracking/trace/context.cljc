(ns hive-ttracking.trace.context
  "W3C Trace Context (https://www.w3.org/TR/trace-context/): the ids of a
   span and the `traceparent` header that carries them to another process.
   Pure; a fn that needs fresh ids takes its source of digits.

   Context   {:trace-id 32 hex :span-id 16 hex :flags 2 hex}: the span new
             spans become children of. :flags is optional and means \"01\",
             sampled."
  (:require [clojure.string :as str]
            [malli.core :as m]))

(def ^:private hex-digits "0123456789abcdef")

(def ^:private hex-digit? (set hex-digits))

(defn- hex?
  "True when `s` is `n` lowercase hex digits."
  [n s]
  (and (string? s) (= n (count s)) (every? hex-digit? s)))

(defn- zeros? [s] (every? #{\0} s))

(defn trace-id?
  "True when `s` is a trace id: 32 lowercase hex digits, not all zero."
  [s]
  (and (hex? 32 s) (not (zeros? s))))

(defn span-id?
  "True when `s` is a span id: 16 lowercase hex digits, not all zero."
  [s]
  (and (hex? 16 s) (not (zeros? s))))

(def TraceId [:fn {:error/message "32 lowercase hex digits, not all zero"} trace-id?])

(def SpanId [:fn {:error/message "16 lowercase hex digits, not all zero"} span-id?])

(def Flags [:fn {:error/message "2 lowercase hex digits"} #(hex? 2 %)])

(def Context
  [:map
   [:trace-id TraceId]
   [:span-id SpanId]
   [:flags {:optional true} Flags]])

(defn hex-id
  "A lowercase hex id of `n` digits drawn with `rand-digit` (fn [] 0..15).
   Never all zeros, which Trace Context forbids."
  [n rand-digit]
  (let [s (apply str (repeatedly n #(nth hex-digits (rand-digit))))]
    (if (zeros? s) (str (subs s 0 (dec n)) "1") s)))

(defn- random-digit [] (rand-int 16))

(defn new-trace-id
  "A fresh trace id."
  ([] (new-trace-id random-digit))
  ([rand-digit] (hex-id 32 rand-digit)))

(defn new-span-id
  "A fresh span id."
  ([] (new-span-id random-digit))
  ([rand-digit] (hex-id 16 rand-digit)))

(defn sampled?
  "True when context `ctx` asks for its spans to be recorded: bit 0 of its
   flags, or no flags at all."
  [{:keys [flags]}]
  (or (nil? flags) (contains? (set "13579bdf") (last flags))))

(defn traceparent
  "The `traceparent` header value of context `ctx`."
  [{:keys [trace-id span-id flags]}]
  (str "00-" trace-id "-" span-id "-" (or flags "01")))

(defn- dash? [s i] (= "-" (subs s i (inc i))))

(defn- fields
  "The four fields of header text `s` by position, or nil. Version 00 is
   exactly 55 characters; a later version may continue after another dash."
  [s]
  (let [n (count s)]
    (when (and (<= 55 n) (dash? s 2) (dash? s 35) (dash? s 52)
               (or (= 55 n) (and (dash? s 55) (not (str/starts-with? s "00")))))
      [(subs s 0 2) (subs s 3 35) (subs s 36 52) (subs s 53 55)])))

(defn parse-traceparent
  "The context `traceparent` header value `s` names, or nil when it is
   absent, malformed, version ff, or has an all-zero id. Case and surrounding
   white space are forgiven."
  [s]
  (when (string? s)
    (when-let [[version trace-id span-id flags] (fields (str/lower-case (str/trim s)))]
      (when (and (hex? 2 version) (not= "ff" version) (hex? 2 flags)
                 (trace-id? trace-id) (span-id? span-id))
        {:trace-id trace-id :span-id span-id :flags flags}))))

(m/=> trace-id? [:=> [:cat :any] :boolean])
(m/=> span-id? [:=> [:cat :any] :boolean])
(m/=> hex-id [:=> [:cat [:int {:min 1}] ifn?] :string])
(m/=> new-trace-id [:function [:=> [:cat] TraceId] [:=> [:cat ifn?] TraceId]])
(m/=> new-span-id [:function [:=> [:cat] SpanId] [:=> [:cat ifn?] SpanId]])
(m/=> sampled? [:=> [:cat [:map [:flags {:optional true} [:maybe Flags]]]] :boolean])
(m/=> traceparent [:=> [:cat Context] :string])
(m/=> parse-traceparent [:=> [:cat :any] [:maybe Context]])
