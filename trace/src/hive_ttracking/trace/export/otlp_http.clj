(ns hive-ttracking.trace.export.otlp-http
  "OTLP/HTTP JSON span exporter: POSTs an ExportTraceServiceRequest to an
   OpenTelemetry collector.

     {:exporter/kind   :otlp-http
      :otlp/endpoint   \"http://localhost:4318/v1/traces\"   ; the default
      :otlp/headers    {\"authorization\" \"Bearer ...\"}
      :otlp/service    \"my-app\"        ; for spans with no source app
      :otlp/scope      \"my-library\"    ; the instrumentation scope
      :otlp/timeout-ms 5000}

   A batch the collector refuses is not sent again. The headers may hold a
   credential: they appear in no answer and in no printed exporter.

   The network is reached through `*post*`, a seam read at call time: a test
   binds a stub. JVM and babashka: only java.net and java.io are named."
  (:require [hive-ttracking.trace.export :as export]
            [hive-ttracking.trace.json :as json]
            [hive-ttracking.trace.otlp :as otlp]
            [hive-ttracking.trace.port :as port])
  (:import [java.net HttpURLConnection URL]))

(def default-endpoint "http://localhost:4318/v1/traces")

(defn- set-header!
  "The JDK repeats a value it refuses in its message, and the value may be a
   credential: refuse it here without repeating it."
  [^HttpURLConnection c k v]
  (try (.setRequestProperty c (str k) (str v))
       (catch IllegalArgumentException _names-the-value
         (throw (ex-info (str "header " k " holds a character HTTP does not allow") {:header (str k)})))))

(defn http-post
  "POST `body` (a string) to `url` with `headers`; answers {:status :body}.
   Follows no redirect, so a header is never sent to another host. Throws on
   a connection failure."
  [url headers body timeout-ms]
  (let [^HttpURLConnection c (.openConnection (URL. url))
        bytes (.getBytes ^String body "UTF-8")]
    (.setRequestMethod c "POST")
    (.setDoOutput c true)
    (.setInstanceFollowRedirects c false)
    (.setConnectTimeout c (int timeout-ms))
    (.setReadTimeout c (int timeout-ms))
    (.setRequestProperty c "Content-Type" "application/json")
    (doseq [[k v] headers] (set-header! c k v))
    (with-open [o (.getOutputStream c)] (.write o bytes))
    (let [status (.getResponseCode c)
          in     (if (< status 400) (.getInputStream c) (.getErrorStream c))]
      {:status status :body (if in (slurp in) "")})))

(def ^:dynamic *post*
  "(fn [url headers body timeout-ms] {:status :body}): how a batch reaches
   the collector. Rebind in tests."
  http-post)

(defn- delivered
  "The answer for `n` spans, given the collector's `response`."
  [n {:keys [status body]}]
  (if (and (number? status) (<= 200 status 299))
    (port/ok n)
    (port/refusal :export/rejected (str "collector answered " status)
                  {:status status :body (subs (str body) 0 (min 500 (count (str body))))})))

(defmethod export/make :otlp-http [cfg]
  (let [{:otlp/keys [endpoint headers service scope timeout-ms]
         :or {endpoint default-endpoint, service "unknown_service"
              scope "hive-ttracking.trace", timeout-ms 5000}} cfg]
    (reify port/ISpanExporter
      (-export! [_ spans]
        (try
          (delivered (count spans)
                     (*post* endpoint headers
                             (json/write (otlp/request spans {:service service :scope scope}))
                             timeout-ms))
          (catch Exception e
            (port/refusal :export/unreachable
                          (str "collector " endpoint " unreachable: " (ex-message e)))))))))
