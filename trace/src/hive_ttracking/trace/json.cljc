(ns hive-ttracking.trace.json
  "EDN to JSON text, enough for spans and OTLP requests, on every host and
   with no JSON library behind it. Keywords keep their namespace (:app/step is
   \"app/step\"), sets and seqs become arrays, a number JSON cannot hold and
   any other value become text. Pure."
  (:require [clojure.string :as str]
            [malli.core :as m]))

(def ^:private short-escapes
  {\" "\\\"" \\ "\\\\" \newline "\\n" \return "\\r" \tab "\\t"})

(defn- code [c] #?(:cljs (.charCodeAt c 0) :default (int c)))

(defn- hex4 [n]
  (let [digits "0123456789abcdef"]
    (apply str (map #(nth digits (bit-and 15 (bit-shift-right n %))) [12 8 4 0]))))

(defn- escape-char
  "The escape of character `c`, or nil when it stands for itself. Halves of a
   surrogate pair are escaped: a lone one has no UTF-8 form."
  [c]
  (or (short-escapes c)
      (let [n (code c)]
        (when (or (< n 32) (<= 0xd800 n 0xdfff))
          (str "\\u" (hex4 n))))))

(defn- text [s]
  (str "\"" (str/escape s escape-char) "\""))

(defn- finite? [x]
  #?(:cljs (js/isFinite x)
     :default (let [d (double x)] (not (or (not= d d) (= d ##Inf) (= d ##-Inf))))))

(defn- number-text [x]
  (cond (not (finite? x)) (text (str x))
        (integer? x)      (str x)
        :else             (str (double x))))

(defn- key-text [k]
  (if (keyword? k) (subs (str k) 1) (str k)))

(defn write
  "JSON text of `x`."
  [x]
  (cond
    (nil? x)     "null"
    (boolean? x) (str x)
    (number? x)  (number-text x)
    (string? x)  (text x)
    (keyword? x) (text (key-text x))
    (map? x)     (str "{" (str/join "," (map (fn [[k v]] (str (text (key-text k)) ":" (write v))) x)) "}")
    (coll? x)    (str "[" (str/join "," (map write x)) "]")
    :else        (text (str x))))

(m/=> write [:=> [:cat :any] :string])
