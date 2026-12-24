(ns hive-ttracking.ci.release-workflow-test
  "The contract of .github/workflows/release.yml, checked as data.

   The repository publishes three coordinates: the root tree (tag v*), time/
   (tag time-v*) and trace/ (tag trace-v*). A published pom is immutable, so
   the workflow must
   (a) gate each release on its own licence check and suite, (b) tag only
   after the deploy succeeded, and (c) release a module only when a push
   changed that module. Run from the repository root: `bb test:bb`."
  (:require [clj-yaml.core :as yaml]
            [clojure.edn :as edn]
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

(deftest push-trigger-covers-every-module
  (let [paths (set (get-in (trigger) ["push" "paths"]))]
    (testing "the root triggers of PR #17 stay"
      (doseq [p ["src/**" "resources/**" "deps.edn" "version.edn" "VERSION"
                 "test/**" "tests.edn" ".github/workflows/**"]]
        (is (contains? paths p) p)))
    (testing "a push to one module starts the workflow"
      (is (contains? paths "time/**"))
      (is (contains? paths "trace/**"))))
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

(def ^:private modules ["time" "trace"])

(deftest a-module-release-job-matches-root
  (doseq [module modules
          :let [id (str "release-" module)]]
    (assert-release-job id (str module "-v"))
    (is (= module (get-in (job id) ["defaults" "run" "working-directory"])))
    (is (str/includes? (get-in (step id (uses "actions/cache")) ["with" "key"])
                       (str module "/deps.edn")))
    (testing (str id ": the tag scan reads no other stream")
      (is (str/includes? (get (step id (named "Resolve release base from tags")) "run" "")
                         (str "git tag -l '" module "-v[0-9]*'"))))
    (testing (str id ": publishes its own coordinate, and the strict licence gate has a LICENSE")
      (is (= (symbol "io.github.hive-agi" (str "hive-ttracking-" module))
             (:lib (edn/read-string (slurp (io/file module "version.edn"))))))
      (is (.isFile (io/file module "LICENSE"))))))

(deftest a-module-is-checked-before-it-can-release
  (let [read-yaml #(yaml/parse-string (slurp (str ".github/workflows/" %)) :keywords false)
        checks    (get-in (read-yaml "modules.yml") ["jobs" "module"])
        ran       (str/join "\n" (keep #(get % "run") (get checks "steps")))]
    (is (= modules (get-in checks ["strategy" "matrix" "module"])))
    (testing "on every host a module promises"
      (doseq [host ["clojure -M:test" "bb test:bb" "node out/test.js"]]
        (is (str/includes? ran host) host)))
    (doseq [caller ["pr.yml" "staging-gate.yml"]]
      (is (= "./.github/workflows/modules.yml"
             (get-in (read-yaml caller) ["jobs" "modules" "uses"]))
          caller))))

;; ── Per-job path gate ───────────────────────────────────────────────────────

(defn- classifier-env []
  (get (some #(when (= "classify" (get % "id")) %) (get (job "changes") "steps")) "env"))

(defn- releases
  "Which modules the classifier releases for `changed` paths, the way the
   step's `grep -qE` reads them: one path per line, any regex may match."
  [changed]
  (let [env (classifier-env)
        hit? (fn [k] (boolean (some #(re-find (re-pattern (get env k)) %) changed)))]
    (cond-> #{}
      (hit? "ROOT_PATHS") (conj :root)
      (hit? "TIME_PATHS") (conj :time)
      (hit? "TRACE_PATHS") (conj :trace))))

(deftest each-release-job-is-gated-on-its-own-paths
  (testing "every release job waits for the classifier and reads its own output"
    (doseq [[id output] {"release" "root" "release-time" "time" "release-trace" "trace"}]
      (is (= "changes" (get (job id) "needs")) id)
      (is (= (str "needs.changes.outputs." output " == 'true'") (get (job id) "if")) id)
      (is (= (str "${{ steps.classify.outputs." output " }}") (get-in (job "changes") ["outputs" output])) id)))
  (testing "the classifier step greps every regex against the pushed diff"
    (let [run (get (some #(when (= "classify" (get % "id")) %) (get (job "changes") "steps")) "run" "")]
      (is (str/includes? run "grep -qE \"$ROOT_PATHS\""))
      (is (str/includes? run "grep -qE \"$TIME_PATHS\""))
      (is (str/includes? run "grep -qE \"$TRACE_PATHS\""))))
  (testing "a time/-only push releases time only"
    (is (= #{:time} (releases ["time/src/hive_ttracking/time/core.cljc"])))
    (is (= #{:time} (releases ["time/VERSION" "time/tests.edn" "time/deps.edn"]))))
  (testing "a trace/-only push releases trace only"
    (is (= #{:trace} (releases ["trace/src/hive_ttracking/trace/span.cljc"])))
    (is (= #{:trace} (releases ["trace/VERSION" "trace/LICENSE" "trace/test/hive_ttracking/trace/read_test.cljc"]))))
  (testing "a root push releases root only, never an unchanged module jar"
    (is (= #{:root} (releases ["src/hive_ttracking/track.clj"])))
    (is (= #{:root} (releases ["VERSION" "version.edn" "deps.edn" "tests.edn"])))
    (is (= #{:root} (releases ["test/hive_ttracking/track_test.clj"]))))
  (testing "a docs-only push releases nothing"
    (is (= #{} (releases ["README.md" "PLAN.md" "time/CHANGELOG.md" "trace/CHANGELOG.md"])))
    (is (= #{} (releases ["README.md"]))))
  (testing "a release.yml change exercises every pipeline"
    (is (= #{:root :time :trace} (releases [".github/workflows/release.yml"])))))
