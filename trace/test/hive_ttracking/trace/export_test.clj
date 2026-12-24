(ns hive-ttracking.trace.export-test
  "The exporters behind their one port. Runs on the JVM and on babashka."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hive-ttracking.trace.export :as export]
            [hive-ttracking.trace.export.otlp-http :as otlp-http]
            [hive-ttracking.trace.export.queued :as queued]
            [hive-ttracking.trace.port :as port])
  (:import [java.net InetAddress ServerSocket]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- span [n]
  {:trace-id (format "%032x" (inc n)) :span-id (format "%016x" (inc n)) :name (str "s" n) :type :app/step
   :start n :end (inc n) :status :ok})

(defn- spans [n] (mapv span (range n)))

(defn- opened [cfg] (:ok (export/open cfg)))

(defn- error-type [answer] (get-in answer [:error :type]))

;; -- opening and fan-out ----------------------------------------------------

(deftest an-unknown-kind-is-refused-not-thrown
  (is (= :export/unavailable (error-type (export/open {:exporter/kind :no-such-provider}))))
  (is (= :export/unavailable (error-type (export/open {}))))
  (is (= :export/unavailable (error-type (export/open {:exporter/kind :file :file/format :xml})))))

(deftest an-exporter-is-known-by-its-name
  (is (= "tempo" (export/exporter-name {:exporter/kind :otlp-http :exporter/name "tempo"})))
  (is (= "otlp-http" (export/exporter-name {:exporter/kind :otlp-http}))))

(deftest one-broken-exporter-does-not-stop-the-others
  (let [seen (atom [])
        bad  (reify port/ISpanExporter (-export! [_ _] (throw (ex-info "broke its word" {}))))
        named [["bad" bad] ["good" (opened {:exporter/kind :memory :memory/atom seen})]]]
    (is (= {} (export/export-all named [])) "nothing is called for an empty batch")
    (let [answers (export/export-all named (spans 2))]
      (is (= :export/threw (error-type (answers "bad"))))
      (is (= {:ok 2} (answers "good")))
      (is (= [(spans 2)] @seen)))))

;; -- OTLP over HTTP ---------------------------------------------------------

(deftest a-batch-is-one-post
  (let [posted (atom [])]
    (binding [otlp-http/*post* (fn [url headers body _] (swap! posted conj [url headers body]) {:status 200 :body "{}"})]
      (is (= {:ok 3} (port/-export! (opened {:exporter/kind :otlp-http :otlp/endpoint "http://collector/v1/traces"
                                             :otlp/headers {"authorization" "Bearer t"} :otlp/service "app" :otlp/scope "lib"})
                                    (spans 3)))))
    (let [[[url headers body] & more] @posted]
      (is (nil? more))
      (is (= ["http://collector/v1/traces" {"authorization" "Bearer t"}] [url headers]))
      (is (every? #(str/includes? body %) ["\"stringValue\":\"app\"" "\"name\":\"lib\"" "\"name\":\"s2\""])))))

(deftest a-collector-that-fails-is-an-answer
  (doseq [[why post] [[:export/rejected (fn [& _] {:status 503 :body "busy"})]
                      [:export/rejected (fn [& _] {:status 302 :body ""})]
                      [:export/unreachable (fn [& _] (throw (java.net.ConnectException. "refused")))]]]
    (binding [otlp-http/*post* post]
      (is (= why (error-type (port/-export! (opened {:exporter/kind :otlp-http}) (spans 1))))))))

(deftest a-credential-is-in-no-answer-and-no-print
  (let [exporter (opened {:exporter/kind :otlp-http :otlp/endpoint "http://127.0.0.1:1/v1/traces"
                          :otlp/headers {"authorization" "Bearer s3cret\n"}})]
    (is (not (str/includes? (pr-str exporter) "s3cret")))
    (let [answer (port/-export! exporter (spans 1))]
      (is (= :export/unreachable (error-type answer)))
      (is (str/includes? (pr-str answer) "authorization") "it says which header")
      (is (not (str/includes? (pr-str answer) "s3cret"))))))

(defn- serve-once!
  "A server that answers one request with `status-line`; a promise of the
   request text."
  [^ServerSocket server status-line]
  (let [got (promise)]
    (future
      (with-open [s (.accept server)]
        (let [in     (io/reader (.getInputStream s))
              head   (loop [ls []] (let [l (.readLine ^java.io.BufferedReader in)] (if (seq l) (recur (conj ls l)) ls)))
              length (some #(let [[k v] (str/split (str/lower-case %) #":\s*")] (when (= "content-length" k) (parse-long v))) head)
              body   (apply str (repeatedly length #(char (.read ^java.io.BufferedReader in))))]
          (doto (.getOutputStream s)
            (.write (.getBytes (str "HTTP/1.1 " status-line "\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}")))
            (.flush))
          (deliver got {:head head :body body}))))
    got))

(deftest the-real-post-reaches-a-real-socket
  (with-open [server (ServerSocket. 0 1 (InetAddress/getLoopbackAddress))]
    (let [got      (serve-once! server "200 OK")
          exporter (opened {:exporter/kind :otlp-http :otlp/headers {"x-org" "hive"}
                            :otlp/endpoint (str "http://127.0.0.1:" (.getLocalPort server) "/v1/traces")})]
      (is (= {:ok 1} (port/-export! exporter (spans 1))))
      (let [{:keys [head body]} (deref got 5000 nil)
            head (map str/lower-case head)]
        (is (= "post /v1/traces http/1.1" (first head)))
        (is (some #{"content-type: application/json"} head))
        (is (some #{"x-org: hive"} head))
        (is (str/starts-with? body "{\"resourceSpans\":["))))))

;; -- files ------------------------------------------------------------------

(defn- temp-dir ^java.io.File []
  (doto (.toFile (Files/createTempDirectory "trace-export" (make-array FileAttribute 0))) (.deleteOnExit)))

(defn- texts [dir]
  (into (sorted-map) (map (juxt #(.getName ^java.io.File %) slurp)) (.listFiles ^java.io.File dir)))

(deftest files-by-format
  (testing "one line per span, appended"
    (let [dir (temp-dir)
          e   (opened {:exporter/kind :file :file/dir (str dir) :file/format :edn})]
      (is (= [{:ok 2} {:ok 1}] [(port/-export! e (spans 2)) (port/-export! e (spans 1))]))
      (is (= (into (spans 2) (spans 1))
             (mapv edn/read-string (str/split-lines (get (texts dir) "spans.edn")))))))
  (testing "one OTLP document per batch"
    (let [dir (temp-dir)
          e   (opened {:exporter/kind :file :file/dir (str dir) :file/prefix "run"})]
      (dotimes [_ 2] (port/-export! e (spans 1)))
      (is (= 2 (count (texts dir))))
      (is (every? #(and (str/starts-with? (key %) "run-") (str/ends-with? (key %) ".otlp.json")) (texts dir)))))
  (testing "a directory that cannot be is a refusal"
    (let [file (java.io.File/createTempFile "not-a-dir" "")]
      (is (= :export/io (error-type (port/-export! (opened {:exporter/kind :file :file/dir (str file)}) (spans 1)))))
      (.delete file))))

;; -- the queue --------------------------------------------------------------

(defn- gated
  "An exporter that says on `entered` that a batch arrived and then waits for
   `gate`; and the atom of the batches it let through."
  []
  (let [entered (promise) gate (promise) seen (atom [])]
    {:entered entered :gate gate :seen seen
     :exporter (reify port/ISpanExporter
                 (-export! [_ ss] (deliver entered true) (deref gate 5000 nil) (swap! seen conj ss) (port/ok (count ss))))}))

(deftest the-caller-never-waits-for-the-exporter
  (let [{:keys [entered gate seen exporter]} (gated)
        q (queued/queued exporter {:capacity 4 :batch 2 :interval-ms 1})]
    (is (= {:ok 2} (port/-export! q (spans 2))))
    (is (deref entered 5000 false) "the worker is now stuck in the exporter")
    (is (= {:ok 4} (port/-export! q (spans 6))) "four fit, two are lost, and we are back at once")
    (is (= :export/queue-full (error-type (port/-export! q (spans 1)))))
    (is (= {:accepted 6 :dropped 3 :exported 0 :held 6} (select-keys (port/-status q) [:accepted :dropped :exported :held])))
    (is (= :export/timeout (error-type (port/-flush! q 20))) "a flush does not wait for ever")
    (deliver gate true)
    (is (= {:ok true} (port/-close! q 5000)))
    (is (= 6 (count (mapcat identity @seen))))
    (is (every? #(<= (count %) 2) @seen) "no batch is larger than asked")
    (is (= {:exported 6 :held 0} (select-keys (port/-status q) [:exported :held])))))

(deftest a-lone-span-goes-out-after-the-interval
  (let [{:keys [entered gate exporter]} (gated)
        q (queued/queued exporter {:batch 100 :interval-ms 5})]
    (deliver gate true)
    (port/-export! q (spans 1))
    (is (deref entered 5000 false))
    (port/-close! q 5000)))

(deftest a-flush-delivers-in-order
  (let [seen (atom [])
        q    (queued/queued (opened {:exporter/kind :memory :memory/atom seen}) {:batch 3 :interval-ms 60000})]
    (port/-export! q (spans 7))
    (is (= {:ok true} (port/-flush! q 5000)))
    (is (= (spans 7) (into [] cat @seen)))
    (is (= [3 3 1] (map count @seen)))
    (port/-close! q 5000)))

(deftest a-failure-is-counted-and-the-queue-goes-on
  (let [answers (atom [(port/refusal :export/rejected "no") ::throw (port/ok 1)])
        q (queued/queued (reify port/ISpanExporter
                           (-export! [_ _] (let [[a] @answers] (swap! answers rest)
                                             (if (= ::throw a) (throw (ex-info "bug" {})) a))))
                         {:batch 1})]
    (port/-export! q (spans 3))
    (is (= {:ok true} (port/-flush! q 5000)))
    (is (= {:exported 1 :failed 2 :last-error {:type :export/threw :message "bug"}}
           (select-keys (port/-status q) [:exported :failed :last-error])))
    (port/-close! q 5000)))

(deftest a-closed-queue-takes-nothing
  (let [seen (atom [])
        q    (queued/queued (opened {:exporter/kind :memory :memory/atom seen}))]
    (port/-export! q (spans 2))
    (is (= {:ok true} (port/-close! q 5000)))
    (is (= [(spans 2)] @seen) "what it held was delivered")
    (is (= :export/closed (error-type (port/-export! q (spans 1)))))
    (is (= {:ok true} (port/-close! q 5000)) "closing twice is fine")
    (is (= {:ok true} (port/-flush! q 5000)))))
