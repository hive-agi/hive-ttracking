(ns hive-ttracking.ci.release-workflow-test
  "The contract of .github/workflows/release.yml, checked as data.

   The repository publishes two coordinates: the root tree (tag v*) and
   time/ (tag time-v*). A published pom is immutable, so the workflow must
   (a) gate each release on its own licence check and suite, (b) tag only
   after the deploy succeeded, and (c) release a module only when a push
   changed that module. Run from the repository root: `bb test:bb`."
  (:require [clj-yaml.core :as yaml]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private workflow
  (delay (yaml/parse-string (slurp ".github/workflows/release.yml")
                            :keywords false)))

(defn- trigger [] (get @workflow true (get @workflow "on")))
(defn- job [id] (get-in @workflow ["jobs" id]))
(defn- steps [id] (get (job id) "steps"))

(defn- step-index
  "Index of the first step of job `id` whose name or `uses` satisfies `pred`."
  [id pred]
  (first (keep-indexed (fn [i s] (when (pred s) i)) (steps id))))

(defn- named [n] #(= n (get % "name")))
(defn- uses [prefix] #(some-> (get % "uses") (str/starts-with? prefix)))
(defn- step [id pred] (some #(when (pred %) %) (steps id)))

(deftest push-trigger-covers-both-modules
  (let [paths (set (get-in (trigger) ["push" "paths"]))]
    (testing "the root triggers of PR #17 stay"
      (doseq [p ["src/**" "resources/**" "deps.edn" "version.edn" "VERSION"
                 "test/**" "tests.edn" ".github/workflows/**"]]
        (is (contains? paths p) p)))
    (testing "a time/-only push starts the workflow"
      (is (contains? paths "time/**"))))
  (is (= ["main" "master"] (get-in (trigger) ["push" "branches"]))))

(defn- assert-release-job
  "The invariants PR #17 set for a release job, for job `id` tagging `prefix`."
  [id prefix]
  (testing (str id ": toolchain")
    (is (= "actions/checkout@v7" (get (step id (uses "actions/checkout")) "uses")))
    (is (= 0 (get-in (step id (uses "actions/checkout")) ["with" "fetch-depth"])))
    (is (= "25" (str (get-in (step id (uses "actions/setup-java")) ["with" "java-version"]))))
    (is (some? (step id (uses "actions/cache"))))
    (is (= "DeLaGuardo/setup-clojure@13.7.0" (get (step id (uses "DeLaGuardo/setup-clojure")) "uses")))
    (is (re-matches #"\d+\.\d+\.\d+\.\d+"
                    (str (get-in (step id (uses "DeLaGuardo/setup-clojure")) ["with" "cli"])))
        "the Clojure CLI is pinned, not latest"))
  (testing (str id ": licence gate")
    (let [run (get (step id (named "Verify licence")) "run" "")]
      (is (str/includes? run "verify-license :strict true"))
      (is (str/includes? run "WARNING: license inconsistency"))))
  (testing (str id ": test guard")
    (is (str/includes? (get (step id (named "Test")) "run" "") "[ -d test ]")))
  (testing (str id ": order: licence, test, bump, deploy, then tag")
    (let [ix (mapv #(step-index id (named %))
                   ["Verify licence" "Test" "Resolve release base from tags"
                    "Bump patch version" "Deploy" "Tag"])]
      (is (every? some? ix) (pr-str ix))
      (is (= ix (sort ix)) (pr-str ix))
      (is (= (dec (count (steps id))) (peek ix)) "Tag is the last step")))
  (testing (str id ": tags " prefix "$VER")
    (is (str/includes? (get (step id (named "Tag")) "run" "")
                       (str "git tag -a \"" prefix "$VER\"")))))

(deftest root-release-job-keeps-pr-17
  (assert-release-job "release" "v")
  (is (nil? (get-in (job "release") ["defaults" "run" "working-directory"]))))

(deftest time-release-job-matches-root
  (assert-release-job "release-time" "time-v")
  (is (= "time" (get-in (job "release-time") ["defaults" "run" "working-directory"])))
  (is (str/includes? (get-in (step "release-time" (uses "actions/cache")) ["with" "key"])
                     "time/deps.edn"))
  (testing "the time tag scan never reads the root v* stream"
    (is (str/includes? (get (step "release-time" (named "Resolve release base from tags")) "run" "")
                       "git tag -l 'time-v[0-9]*'")))
  (testing "the strict licence gate in time/ has a LICENSE to read"
    (is (.isFile (io/file "time/LICENSE")))))

;; ── Per-job path gate ───────────────────────────────────────────────────────

(defn- classifier-env []
  (get (some #(when (= "classify" (get % "id")) %) (get (job "changes") "steps")) "env"))

(defn- releases
  "Which modules the classifier releases for `changed` paths, the way the
   step's `grep -qE` reads them: one path per line, either regex may match."
  [changed]
  (let [env (classifier-env)
        hit? (fn [k] (boolean (some #(re-find (re-pattern (get env k)) %) changed)))]
    (cond-> #{}
      (hit? "ROOT_PATHS") (conj :root)
      (hit? "TIME_PATHS") (conj :time))))

(deftest each-release-job-is-gated-on-its-own-paths
  (testing "both release jobs wait for the classifier and read their own output"
    (is (= "changes" (get (job "release") "needs")))
    (is (= "changes" (get (job "release-time") "needs")))
    (is (= "needs.changes.outputs.root == 'true'" (get (job "release") "if")))
    (is (= "needs.changes.outputs.time == 'true'" (get (job "release-time") "if"))))
  (testing "the classifier step greps both regexes against the pushed diff"
    (let [run (get (some #(when (= "classify" (get % "id")) %) (get (job "changes") "steps")) "run" "")]
      (is (str/includes? run "grep -qE \"$ROOT_PATHS\""))
      (is (str/includes? run "grep -qE \"$TIME_PATHS\""))))
  (testing "a time/-only push releases time only"
    (is (= #{:time} (releases ["time/src/hive_ttracking/time/core.cljc"])))
    (is (= #{:time} (releases ["time/VERSION" "time/tests.edn" "time/deps.edn"]))))
  (testing "a root push releases root only, never an unchanged time jar"
    (is (= #{:root} (releases ["src/hive_ttracking/track.clj"])))
    (is (= #{:root} (releases ["VERSION" "version.edn" "deps.edn" "tests.edn"])))
    (is (= #{:root} (releases ["test/hive_ttracking/track_test.clj"]))))
  (testing "a docs-only push releases nothing"
    (is (= #{} (releases ["README.md" "PLAN.md" "time/CHANGELOG.md"])))
    (is (= #{} (releases ["README.md"]))))
  (testing "a release.yml change exercises both pipelines"
    (is (= #{:root :time} (releases [".github/workflows/release.yml"])))))
