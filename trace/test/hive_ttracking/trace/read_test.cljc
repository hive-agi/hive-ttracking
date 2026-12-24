(ns hive-ttracking.trace.read-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hive-ttracking.trace.read :as read]
            [hive-ttracking.trace.span :as span]))

(defn- span [id parent nm & {:as m}]
  (merge {:trace-id "t1" :span-id id :name nm :type :app/step :kind :internal :start 0 :end 1 :status :ok}
         (when parent {:parent-id parent})
         m))

(deftest the-kind-follows-the-type-unless-said
  (is (= :client (span/kind-of {:type :http/client})))
  (is (= :server (span/kind-of {:type :http/server})))
  (is (= :internal (span/kind-of {:type :app/step})))
  (is (= :producer (span/kind-of {:type :http/client :kind :producer}))))

(deftest a-span-seen-twice-is-kept-once
  (is (= ["first" "other"]
         (map :name (span/dedupe-spans [(span "a" nil "first") (span "a" nil "again") (span "b" nil "other")])))))

(deftest the-tree-nests-children-and-marks-orphans
  (let [t (read/tree [(span "a" nil "root") (span "b" "a" "child") (span "c" "zz" "orphan")])]
    (is (= #{"root" "orphan"} (set (map :name t))))
    (is (= ["child"] (map :name (:children (first (filter #(= "root" (:name %)) t))))))
    (is (:orphan? (first (filter #(= "orphan" (:name %)) t))))))

(deftest a-summary-says-what-a-trace-was
  (is (= [{:trace-id "t1" :name "root" :type :app/step :start 0 :end 30 :ms 30 :spans 2 :errors 1
           :types #{:app/step} :actors #{"ling"} :apps #{"api"}}]
         (read/summaries [(span "a" nil "root" :end 20 :actor "ling" :source {:target "api"})
                          (span "b" "a" "child" :start 5 :end 30 :status :error)]))))

(deftest findings-name-the-chain-of-causes
  (let [spans [(span "a" nil "click Save" :type :ui/click)
               (span "b" "a" "POST /api/save" :type :http/client :kind :client
                     :attrs {:http.response.status_code 500} :status :error)
               (span "c" nil "uncaught: x" :type :error/uncaught :status :error)
               (span "d" "a" ":todo/saved" :end 900)]
        fs    (read/findings spans)]
    (is (= #{:http-server-error :error-without-cause :slow} (set (map :finding fs))))
    (is (= ["click Save" "POST /api/save"] (:path (first (filter #(= :http-server-error (:finding %)) fs)))))
    (is (not-any? #(= :slow (:finding %)) (read/findings spans {:slow-ms 5000})) "the slow threshold is an option")))

(deftest a-span-without-a-type-reads-like-any-other
  (let [bare (dissoc (span "a" nil "chat m") :type)]
    (is (= [#{:app/step}] (map :types (read/summaries [bare (span "b" "a" "step")]))))
    (is (= ["chat m"] (map :name (read/metrics [bare]))))
    (is (str/ends-with? (first (read/outline [bare])) " ok chat m"))))

(deftest a-cycle-of-parents-still-ends
  (let [spans [(span "a" "b" "one" :status :error) (span "b" "a" "two")]]
    (is (= ["two" "one"] (take-last 2 (:path (first (read/findings spans))))))))

(deftest metrics-are-red-per-span-name
  (let [x (first (read/metrics [(span "a" nil "GET /x" :end 10) (span "b" nil "GET /x" :end 30 :status :error)
                                (span "c" nil "other" :end 5)]))]
    (is (= ["GET /x" 2 1 0.5] ((juxt :name :count :errors :error-rate) x)))
    (is (= 10 (get-in x [:ms :min])))
    (is (= 30 (get-in x [:ms :max])))))

(deftest an-outline-reads-as-a-story
  (let [spans [(span "a" nil "eval" :end 12)
               (span "b" "a" "GET" :start 2 :end 4 :status :error :attrs {:http.request.method "GET"} :error {:message "no"})]]
    (is (= ["+0.0ms 12.0ms ok app/step eval" "  +2.0ms 2.0ms error app/step GET  GET error=\"no\""]
           (mapv #(str/replace % "+0ms 12ms" "+0.0ms 12.0ms")
                 (mapv #(str/replace % "+2ms 2ms" "+2.0ms 2.0ms") (read/outline spans)))))
    (testing "the caller says which attributes tell the most"
      (is (str/ends-with? (first (read/outline spans {:hints (constantly ["seen"])})) "  seen")))))

(def ^:private forest
  "Spans of a few traces, each with a parent among those before it, or none."
  (gen/fmap (fn [rows]
              (vec (map-indexed (fn [i [trace up start took]]
                                  (cond-> {:trace-id (str "t" trace) :span-id (str i) :name (str "s" i)
                                           :type :app/step :start start :end (+ start took)}
                                    (< up i) (assoc :parent-id (str up))))
                                rows)))
            (gen/vector (gen/tuple (gen/choose 0 2) (gen/choose 0 12) (gen/choose 0 100) (gen/choose 0 50)) 0 12)))

(defspec the-timeline-loses-and-repeats-no-span 200
  (prop/for-all [spans forest]
    (= (sort (map :span-id spans))
       (sort (map :span-id (read/timeline spans))))))
