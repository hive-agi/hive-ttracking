(ns hive-ttracking.trace.context-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hive-ttracking.trace.context :as ctx]))

(def ^:private trace-id "4bf92f3577b34da6a3ce929d0e0e4736")
(def ^:private span-id "00f067aa0ba902b7")
(def ^:private header (str "00-" trace-id "-" span-id "-01"))

(def ^:private digit (gen/choose 0 15))

(defn- id-of [n] (gen/fmap (fn [ds] (ctx/hex-id n (let [left (atom ds)] #(let [d (first @left)] (swap! left rest) d))))
                           (gen/vector digit n)))

(deftest a-header-names-its-context
  (is (= {:trace-id trace-id :span-id span-id :flags "01"} (ctx/parse-traceparent header)))
  (testing "case and white space are forgiven"
    (is (= (ctx/parse-traceparent header) (ctx/parse-traceparent (str "  " (str/upper-case header) " "))))))

(deftest a-later-version-may-carry-more
  (is (= trace-id (:trace-id (ctx/parse-traceparent (str "01" (subs header 2))))))
  (is (= trace-id (:trace-id (ctx/parse-traceparent (str "01" (subs header 2) "-what-comes-next")))))
  (is (nil? (ctx/parse-traceparent (str "01" (subs header 2) "xx"))) "but only after a dash")
  (is (nil? (ctx/parse-traceparent (str header "-extra"))) "and version 00 may not"))

(deftest a-malformed-header-names-nothing
  (doseq [[why s] {"absent"          nil
                   "empty"           ""
                   "not text"        42
                   "version ff"      (str "ff" (subs header 2))
                   "short trace id"  (str "00-4bf92f-" span-id "-01")
                   "all-zero trace"  (str "00-" (apply str (repeat 32 "0")) "-" span-id "-01")
                   "all-zero span"   (str "00-" trace-id "-" (apply str (repeat 16 "0")) "-01")
                   "not hex"         (str "00-" (str/replace trace-id "4" "g") "-" span-id "-01")
                   "flags not hex"   (str "00-" trace-id "-" span-id "-zz")
                   "other separator" (str/replace header "-" "_")}]
    (is (nil? (ctx/parse-traceparent s)) why)))

(deftest ids-are-never-all-zero
  (is (= "0000001" (ctx/hex-id 7 (constantly 0))))
  (is (ctx/trace-id? (ctx/new-trace-id (constantly 0))))
  (is (ctx/span-id? (ctx/new-span-id (constantly 0)))))

(deftest fresh-ids-differ
  (is (= 100 (count (set (repeatedly 100 ctx/new-trace-id)))))
  (is (every? ctx/span-id? (repeatedly 100 ctx/new-span-id))))

(deftest the-sampled-bit-decides
  (is (ctx/sampled? {}) "no flags: sampled")
  (is (ctx/sampled? {:flags "01"}))
  (is (ctx/sampled? {:flags "03"}))
  (is (not (ctx/sampled? {:flags "00"})))
  (is (not (ctx/sampled? {:flags "02"}))))

(defspec every-header-written-reads-back 200
  (prop/for-all [t (id-of 32) s (id-of 16) flags (gen/elements ["00" "01" "ff"])]
    (let [c {:trace-id t :span-id s :flags flags}]
      (= c (ctx/parse-traceparent (ctx/traceparent c))))))
