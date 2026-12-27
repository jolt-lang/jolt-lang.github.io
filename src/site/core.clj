(ns site.core
  (:require
    [jolt.time]
    [jolt.fs :as fs]
    [clojure.java.io :as io]
    [clojure.string :as string]
    [site.util :as util]
    [selmer.parser :as parser]
    [plumeria.core :as http]
    [plumeria.static :as static]
    [site.llms :as llms]
    [site.search :as search]))

(parser/set-resource-path! (io/resource "templates"))

(def output-dir "docs")

(defn render-page [[url template params]]
  (let [path (str output-dir url)]
    (fs/create-dirs (fs/parent path))
    (spit path (parser/render-file (str template)
                                   (assoc params
                                          :page template
                                          :canonical (string/replace url #"index\.html$" ""))))))

(defn translated-topics [docs]
  (mapv
    (fn [[doc-id title type]]
      [(string/replace doc-id #"\.md$" ".html") title type])
    (:topics docs)))

(defn render-doc [docs doc-id]
  (let [translated-topics (translated-topics docs)]
  (merge
      {:title  (get-in docs [:docs-by-topic doc-id])
        :topics    (filter #(= "topic" (nth % 2)) translated-topics)
        :apis      (filter #(= "api" (nth % 2)) translated-topics)
        :reference (filter #(= "reference" (nth % 2)) translated-topics)
        :libs      (filter #(= "lib" (nth % 2)) translated-topics)}
      (get docs doc-id))))

(defn doc-page [docs doc-id]
  [(str "/docs/" (string/replace doc-id #"\.md$" ".html"))
   "docs.html"
   (assoc (render-doc docs doc-id)
          :nav (if (= doc-id "get-involved.md") "get-involved" "docs"))])

(defn pages [docs]
  (into
    [["/index.html" "home.html" {:nav "home"}]
     ["/404.html" "404.html"]]
    (map (partial doc-page docs) (keys (dissoc docs :docs-by-topic :topics)))))

(defn generate! []
  (when (fs/exists? output-dir)
    (fs/delete-tree output-dir))
  (fs/copy-tree "resources/static" output-dir {:replace-existing true})
  (let [docs (util/generate-docs)]
    (spit (str output-dir "/search-documents.json") (search/build-documents docs))
    (spit (str output-dir "/llms-full.txt")
          (llms/full-document (util/load-doc-pages)))
    (when-let [versions (llms/versions-document)]
      (spit (str output-dir "/llms-versions.txt") versions))
    (doseq [page (pages docs)]
      (render-page page))))

(defn app []
  (static/wrap-static
    (constantly {:status 404
                 :headers {"Content-Type" "text/plain; charset=utf-8"}
                 :body "Not found"})
    output-dir
    {:index-files ["index.html"]}))

(defn -main [& args]
  (generate!)
  (if (= (first args) "build")
    (println "Site generated in" output-dir)
    (let [port (Integer/parseInt (or (first args) "3000"))]
      (println (str "Site generated. Starting server at http://localhost:" port))
      (http/run-server (app) {:port port :host "127.0.0.1"})
      ;; run-server returns at once; keep the process up while fibers serve.
      @(promise))))

(comment
  (generate!))
