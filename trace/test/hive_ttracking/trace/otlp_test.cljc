(ns hive-ttracking.trace.otlp-test
  (:require #?(:bb [cheshire.core :as cheshire]
               :clj [clojure.data.json :as data-json])
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hive-ttracking.trace.json :as json]
            [hive-ttracking.trace.otlp :as otlp]))

(defn- parse
  "What the host's own JSON reader makes of `text`: a second opinion."
  [text]
  #?(:cljs (js->clj (js/JSON.parse text))
     :bb   (cheshire/parse-string text)
     :clj  (data-json/read-str text)))

(def ^:private trace-id "11111111111111111111111111111111")

(def ^:private spans
  [{:trace-id trace-id :span-id "aaaaaaaaaaaaaaaa" :name "GET /x" :type :http/server :start 0 :end 1
    :status :ok :actor "ling" :attrs {:http.request.method "GET" :n 3 :ratio 0.5 :on true :op :app/run :many [1 2]}
    :source {:target "api"}}
   {:trace-id trace-id :span-id "bbbbbbbbbbbbbbbb" :parent-id "aaaaaaaaaaaaaaaa" :name "boom" :type :app/step
    :start 1 :status :error :error {:message "x" :class "E" :stack "at y"}}])

(def ^:private request (otlp/request spans {:service "fallback" :scope "my.lib"}))

(defn- wire [nm]
  (->> (:resourceSpans request) (mapcat (comp :spans first :scopeSpans)) (filter #(= nm (:name %))) first))

(defn- attrs [s] (into {} (map (juxt :key :value)) (:attributes s)))

(deftest nanos-keeps-every-digit
  (is (= "1700000000123500000" (otlp/nanos 1700000000123.5)) "a double of epoch ms carries sub-ms digits")
  (is (= "1795614066691816000" (otlp/nanos 1795614066691.816)) "as performance.timeOrigin + now() gives them")
  (is (= "1000000" (otlp/nanos 1)))
  (is (= "1001000000" (otlp/nanos 1000.9999999))))

#?(:cljs nil
   :default
   (deftest a-ratio-keeps-every-nanosecond
     (is (= "1795614066691816123" (otlp/nanos (/ 1795614066691816123 1000000))))
     (is (= "5000000000" (otlp/nanos (/ 5000000000 1000000))))))

(deftest a-span-of-another-vocabulary
  (let [wire (fn [s] (-> (otlp/request [(merge {:trace-id trace-id :span-id "aaaaaaaaaaaaaaaa" :name "chat m"
                                                :kind :client :start 0 :end 1 :attrs {(keyword "gen_ai.operation.name") "chat"}}
                                               s)]
                                       {:service "a" :scope "my.lib"})
                         (get-in [:resourceSpans 0 :scopeSpans 0 :spans 0])))]
    (is (= [{:key "gen_ai.operation.name" :value {:stringValue "chat"}}] (:attributes (wire {})))
        "no type, so no attribute of the scope's own")
    (is (= [{:code 1} {} {:code 2}] (map #(:status (wire {:status %})) [nil :unset :error])))
    (is (= "vendor=x,other=y" (:traceState (wire {:trace-state "vendor=x,other=y"}))))
    (is (not (contains? (wire {:trace-state nil}) :traceState)))))

(deftest one-resource-per-app
  (is (= ["api" "fallback"]
         (map #(-> % :resource :attributes first :value :stringValue) (:resourceSpans request)))
      "service.name from the span's source, else the exporter's")
  (is (= #{"my.lib"} (set (map #(-> % :scopeSpans first :scope :name) (:resourceSpans request))))))

(deftest oldest-first-unless-the-order-is-the-writers
  (let [names (fn [opts] (->> (otlp/request [(assoc (second spans) :start 5) (assoc (second spans) :name "early")]
                                            (merge {:service "a" :scope "s"} opts))
                              :resourceSpans first :scopeSpans first :spans (map :name)))]
    (is (= ["early" "boom"] (names {})))
    (is (= ["boom" "early"] (names {:as-given? true})))))

(deftest a-span-in-the-collector's-words
  (let [s (wire "GET /x") a (attrs s)]
    (is (= 2 (:kind s)) "SERVER is 2")
    (is (= [trace-id "aaaaaaaaaaaaaaaa" nil] ((juxt :traceId :spanId :parentSpanId) s)))
    (is (= {:code 1} (:status s)))
    (is (= {:stringValue "GET"} (a "http.request.method")))
    (is (= {:intValue "3"} (a "n")) "OTLP JSON writes a 64-bit integer as text")
    (is (= {:doubleValue 0.5} (a "ratio")))
    (is (= {:boolValue true} (a "on")))
    (is (= {:stringValue "app/run"} (a "op")))
    (is (= {:stringValue "[1 2]"} (a "many")))
    (is (= [{:stringValue "http/server"} {:stringValue "ling"}] [(a "my.lib.type") (a "my.lib.actor")])
        "type and actor go under the scope's name")))

(deftest an-error-in-the-collector's-words
  (let [s (wire "boom") a (attrs s)]
    (is (= {:code 2 :message "x"} (:status s)))
    (is (= "aaaaaaaaaaaaaaaa" (:parentSpanId s)))
    (is (= (:startTimeUnixNano s) (:endTimeUnixNano s)) "an unfinished span ends where it starts")
    (is (= [{:stringValue "x"} {:stringValue "E"} {:stringValue "at y"}]
           (map a ["exception.message" "exception.type" "exception.stacktrace"])))))

(deftest the-request-is-json
  (is (= trace-id (get-in (parse (json/write request)) ["resourceSpans" 0 "scopeSpans" 0 "spans" 0 "traceId"]))))

(deftest json-says-what-it-cannot-hold-as-text
  (is (= {"a" nil "app/b" "x/y" "c" "##Inf"}
         (-> (parse (json/write {:a nil :app/b :x/y :c ##Inf}))
             (update "c" {"Infinity" "##Inf"}))))
  (testing "a set is an array"
    (is (= [1] (parse (json/write #{1}))))))

(deftest json-escapes-what-the-grammar-forbids
  (is (= "\"\\u0000\\u001f\\n\\t\\\"\\\\/é\"" (json/write "\u0000\u001f\n\t\"\\/é"))
      "a lenient reader takes a raw control character; a collector does not")
  (is (= "\"\\ud83d\"" (json/write (subs "\ud83d\ude00" 0 1))) "half a pair has no UTF-8 form"))

(def ^:private json-value
  (gen/recursive-gen
   (fn [inner] (gen/one-of [(gen/vector inner) (gen/map gen/string inner)]))
   (gen/one-of [gen/string gen/small-integer gen/boolean (gen/return nil)
                (gen/elements ["\u0000" "\u001f" "\"\\/" "\u2028" "\ud83d\ude00" "é\n\t"])])))

(defspec every-host-reads-back-what-was-written 200
  (prop/for-all [x json-value]
    (= x (parse (json/write x)))))
