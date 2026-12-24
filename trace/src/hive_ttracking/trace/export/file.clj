(ns hive-ttracking.trace.export.file
  "File span exporter: what a run leaves behind for later analysis.

     {:exporter/kind :file
      :file/dir      \"target/traces\"     ; the default
      :file/format   :otlp-json          ; or :jsonl, :edn
      :file/prefix   \"spans\"
      :otlp/service  \"my-app\"
      :otlp/scope    \"my-library\"}

   :otlp-json writes one OTLP/JSON document per batch
   (<prefix>-<millis>-<n>.otlp.json), the form the collector's file receiver
   and Jaeger's upload read. :jsonl and :edn append one span per line to
   <prefix>.jsonl / <prefix>.edn, the forms jq, DuckDB and a REPL read. File
   names come from config only; nothing in a span reaches a path."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [hive-ttracking.trace.export :as export]
            [hive-ttracking.trace.json :as json]
            [hive-ttracking.trace.otlp :as otlp]
            [hive-ttracking.trace.port :as port]))

(def formats #{:otlp-json :jsonl :edn})

(defn- edn-text [x]
  (binding [*print-length* nil, *print-level* nil, *print-meta* false, *print-namespace-maps* false]
    (pr-str x)))

(defn- lines [f spans] (str (str/join "\n" (map f spans)) "\n"))

(defn render
  "Text of `spans` in `format`: [file-suffix text append?]. Pure."
  [format spans opts]
  (case format
    :jsonl     [".jsonl" (lines json/write spans) true]
    :edn       [".edn" (lines edn-text spans) true]
    :otlp-json [".otlp.json" (json/write (otlp/request spans opts)) false]))

(defmethod export/make :file [cfg]
  (let [{:file/keys [dir prefix] fmt :file/format
         :otlp/keys [service scope]
         :or {dir "target/traces", prefix "spans", fmt :otlp-json
              service "unknown_service", scope "hive-ttracking.trace"}} cfg
        fmt     (keyword fmt)
        counter (atom 0)]
    (when-not (formats fmt)
      (throw (ex-info (str "unknown span file format " fmt "; use otlp-json, jsonl or edn")
                      {:file/format fmt})))
    (reify port/ISpanExporter
      (-export! [_ spans]
        (try
          (let [[suffix text append?] (render fmt spans {:service service :scope scope})
                n    (swap! counter inc)
                file (io/file dir (if append?
                                    (str prefix suffix)
                                    (str prefix "-" (System/currentTimeMillis) "-" n suffix)))]
            (io/make-parents file)
            (spit file text :append append?)
            (port/ok (count spans)))
          (catch Exception e
            (port/refusal :export/io (str "cannot write spans under " dir ": " (ex-message e)))))))))
