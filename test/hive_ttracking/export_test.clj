(ns hive-ttracking.export-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hive-ttracking.clock :as clock]
            [hive-ttracking.core :as tt]
            [hive-ttracking.export :as export]
            [hive-ttracking.span :as span]
            [hive-ttracking.trace.context :as w3c]
            [hive-ttracking.trace.export :as exporters]
            [hive-ttracking.trace.export.queued :as queued]
            [hive-ttracking.trace.port :as port]
            [hive-ttracking.trace.span :as trace-span]
            [hive-ttracking.tracecontext :as tc]
            [hive-ttracking.track :as track]
            [malli.core :as m])
  (:import (java.time Instant)))

(def caller (tc/parse "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"))

(def span-uuid #uuid "0b6f1c1e-5a43-4c52-9d3e-2f8f0a7c1b22")

(defn- memory []
  (let [batches (atom [])]
    {:exporter (exporters/make {:exporter/kind :memory :memory/atom batches})
     :sent     #(vec (mapcat identity @batches))}))

(defn- exporting
  ([exporter] (exporting exporter {}))
  ([exporter opts]
   (export/tracker (track/make-atom-tracker {:max-open 16 :max-closed 16 :ttl-ms nil}) exporter opts)))

(defn- closed [overrides]
  (merge (track/map->Span {:id span-uuid :name :db/fetch :t0 5000000 :t1 7500000
                           :tags {:rows 3} :result {:ok true :value :secret-value} :samples []})
         overrides))

(def anchor {:nano 10000000 :epoch-ms 1700000000000.0})

;; ---------------------------------------------------------------------------
;; The projection
;; ---------------------------------------------------------------------------

(deftest a-closed-span-becomes-a-trace-span
  (is (= {:trace-id "0b6f1c1e5a434c529d3e2f8f0a7c1b22"
          :span-id  "9d3e2f8f0a7c1b22"
          :name     "db/fetch"
          :type     :tt/track
          :kind     :internal
          :start    1699999999995.0
          :end      1699999999997.5
          :status   :ok
          :attrs    {:rows 3}}
         (export/->span (closed {}) anchor {}))))

(deftest a-span-in-a-remote-trace-keeps-its-parent-and-hides-the-plumbing
  (let [out (export/->span (span/with-trace-parent (closed {}) caller) anchor {})]
    (is (= (:trace-id caller) (:trace-id out)))
    (is (= (:parent-id caller) (:parent-id out)))
    (is (= {:rows 3} (:attrs out)))))

(deftest a-local-parent-counts-only-inside-a-named-trace
  (let [parent (closed {:id #uuid "11111111-2222-4333-8444-555555555555"})
        child  (span/with-parent (closed {}) parent)]
    (is (not (contains? (export/->span child anchor {}) :parent-id)))
    (is (= (span/w3c-span-id parent)
           (:parent-id (export/->span (span/tag child :w3c/trace-id (:trace-id caller)) anchor {}))))))

(deftest a-failure-keeps-its-text-home-unless-asked
  (let [failed (closed {:result {:ok false :error "bad password hunter2"}})]
    (is (= :error (:status (export/->span failed anchor {}))))
    (is (not (str/includes? (pr-str (export/->span failed anchor {})) "hunter2")))
    (is (= {:message "bad password hunter2"}
           (:error (export/->span failed anchor {:error-text? true}))))))

(deftest what-cannot-be-a-trace-span-is-nil
  (is (nil? (export/->span (closed {:t1 nil}) anchor {})))
  (is (nil? (export/->span (closed {:id :not-a-uuid}) anchor {}))))

(defspec every-projection-is-a-valid-trace-span 200
  (prop/for-all [id     gen/uuid
                 nm     (gen/one-of [gen/keyword gen/keyword-ns gen/string-alphanumeric gen/symbol])
                 tags   (gen/map (gen/one-of [gen/keyword gen/string-alphanumeric gen/small-integer])
                                 gen/simple-type-printable)
                 took   gen/nat
                 ok?    gen/boolean
                 remote gen/boolean]
    (let [s   (cond-> (closed {:id id :name nm :tags tags :t1 (+ 5000000 took)
                               :result {:ok ok? :error "e"}})
                remote (span/with-trace-parent caller))
          out (export/->span s anchor {:error-text? true})]
      (and (m/validate trace-span/Span out)
           (<= (:start out) (:end out))
           (= remote (= (:trace-id caller) (:trace-id out)))
           (= ok? (not (trace-span/failed? out)))))))

;; ---------------------------------------------------------------------------
;; The sink and the tracker
;; ---------------------------------------------------------------------------

(deftest tracked-work-reaches-the-exporter
  (let [{:keys [exporter sent]} (memory)
        at     (Instant/parse "2026-12-24T12:00:00.250Z")
        answer (clock/with-fixed at
                 (tt/with-tracker (exporting exporter)
                   (tt/track {:name :work :tags {:k "v"}} (Thread/sleep 2) :done)))
        [out & more] (sent)]
    (is (= :done (:result answer)))
    (is (nil? more))
    (is (= "work" (:name out)))
    (is (= "v" (get-in out [:attrs :k])))
    (is (<= 2 (trace-span/duration out)))
    (is (<= -1000 (- (:end out) (.toEpochMilli at)) 0))))

(deftest tracked-work-joins-the-callers-trace
  (let [{:keys [exporter sent]} (memory)]
    (tt/with-tracker (exporting exporter {:trace-context (constantly caller)})
      (tt/track {:name :a} 1)
      (tt/track {:name :b} (throw (ex-info "no" {}))))
    (is (= [["a" :ok] ["b" :error]] (map (juxt :name :status) (sent))))
    (is (= #{[(:trace-id caller) (:parent-id caller)]} (set (map (juxt :trace-id :parent-id) (sent)))))
    (is (apply distinct? (map :span-id (sent))))))

(deftest an-unsampled-caller-gets-no-span
  (let [{:keys [exporter sent]} (memory)]
    (tt/with-tracker (exporting exporter {:trace-context (constantly (assoc caller :flags "00"))})
      (is (= 1 (:result (tt/track {:name :quiet} 1)))))
    (is (= [] (sent)))))

(deftest a-broken-exporter-does-not-reach-the-work
  (let [broken (reify port/ISpanExporter
                 (-export! [_ _] (throw (RuntimeException. "backend down"))))]
    (tt/with-tracker (exporting broken)
      (is (= 1 (:result (tt/track {:name :work} 1)))))
    (is (= :export/threw (get-in (span/record! (export/sink broken) (closed {})) [:error :type])))))

(deftest samples-still-reach-the-inner-tracker
  (let [{:keys [exporter]} (memory)
        t (exporting exporter)
        s (track/start-span t :work {})]
    (is (= [:rows] (map :k (:samples (track/record-sample t (:id s) :rows 3)))))))

(deftest the-sink-answers
  (let [{:keys [exporter sent]} (memory)
        s (export/sink exporter)]
    (is (= {:ok 1} (span/record! s (closed {}))))
    (is (= {:ok 0} (span/flush! s)))
    (is (= :export/not-exportable (get-in (span/record! s (closed {:t1 nil})) [:error :type])))
    (is (= :export/write-only (get-in (span/query s any?) [:error :type])))
    (is (= 1 (count (sent)))))
  (testing "flush! waits for an exporter that holds spans"
    (let [{:keys [exporter sent]} (memory)
          q (queued/queued exporter)
          s (export/sink q)]
      (try
        (span/record! s (closed {}))
        (is (port/ok? (span/flush! s)))
        (is (= 1 (count (sent))))
        (finally (port/-close! q 1000))))))

;; ---------------------------------------------------------------------------
;; One codec, two readings
;; ---------------------------------------------------------------------------

(def gen-header
  (gen/let [version (gen/elements ["00" "01" "ff"])
            seed    gen/large-integer
            flags   (gen/elements ["00" "01" "ab"])
            dress   (gen/elements [identity str/upper-case #(str " " %) #(str % "\n")])]
    (let [r  (java.util.Random. seed)
          rd #(.nextInt r 256)]
      (dress (str version "-" (tc/new-trace-id rd) "-" (tc/new-span-id rd) "-" flags)))))

(defspec the-root-reads-exactly-what-the-module-writes 500
  (prop/for-all [s gen-header]
    (let [strict (tc/parse-traceparent s)
          read   (w3c/parse-traceparent s)]
      (if strict
        (= s (w3c/traceparent read) (tc/format-traceparent strict))
        (or (nil? read) (not= s (w3c/traceparent read)))))))
