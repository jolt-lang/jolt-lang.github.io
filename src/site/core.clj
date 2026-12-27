(ns site.core
  (:require
    [me.raynes.fs :as fs]
    [clojure.java.io :as io]
    [clojure.string :as string]
    [site.util :as util]
    [selmer.parser :as parser]
    [selmer.filters :refer [add-filter!]]
    [markdown.core :refer [md-to-html-string]]
    [ring.adapter.jetty :as jetty]
    [ring.middleware.file :refer [wrap-file]]
    [ring.middleware.content-type :refer [wrap-content-type]]
    [ring.middleware.not-modified :refer [wrap-not-modified]]
    [site.llms :as llms]
    [site.search :as search]
    [site.api :as api]
    [site.api-render :as api-render]))

(parser/set-resource-path! (clojure.java.io/resource "templates"))

(add-filter! :markdown (fn [content] [:safe (md-to-html-string content)]))

(def output-dir "docs")

(defn- strip-trailing-whitespace [content]
  (string/replace content #"(?m)[ \t]+$" ""))

(defn render-page [[url template params]]
  (let [path (str output-dir url)
        content (parser/render-file (str template)
                                    (assoc params
                                           :page template
                                           :canonical (string/replace url #"index\.html$" "")))]
    (io/make-parents path)
    (spit path (cond-> content
                 (string/starts-with? url "/api/") strip-trailing-whitespace))))

(defn translated-topics [docs]
  (mapv
    (fn [[doc-id title type]]
      [(string/replace doc-id #".md$" ".html") title type])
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
  [(str "/docs/" (string/replace doc-id #".md$" ".html"))
   "docs.html"
   (assoc (render-doc docs doc-id)
          :nav (if (= doc-id "get-involved.md") "get-involved" "docs"))])

(defn pages [docs]
  (into
    [["/index.html" "home.html" {:nav "home"}]
     ["/404.html" "404.html"]]
    (map (partial doc-page docs) (keys (dissoc docs :docs-by-topic :topics)))))

(defn generate! []
  (let [manifest (api/load-manifest
                   (or (System/getenv "JOLT_API_MANIFEST") api/latest-stable-url))
        docs (util/generate-docs)
        api-pages (api-render/pages manifest)]
    (fs/delete-dir output-dir)
    (fs/copy-dir "resources/static" output-dir)
    (spit (str output-dir "/search-documents.json")
          (search/build-documents
            docs
            (mapcat (fn [[url _ {:keys [title content]}]]
                      (map #(assoc %
                                   :release (get-in manifest [:jolt :version])
                                   :revision (get-in manifest [:jolt :revision]))
                           (search/page-sections title url content)))
                    api-pages)))
    (spit (str output-dir "/llms-full.txt")
          (strip-trailing-whitespace
            (llms/full-document (util/load-doc-pages)
                                (api-render/llms-pages manifest))))
    (api/write-manifest! manifest (str output-dir "/api/jolt-api.edn"))
    (when-let [versions (llms/versions-document)]
      (spit (str output-dir "/llms-versions.txt") versions))
    (doseq [page (concat (pages docs) api-pages)]
      (render-page page))))

(defn wrap-index [handler]
  (fn [request]
    (let [uri (:uri request)]
      (handler
        (if (string/ends-with? uri "/")
          (assoc request :uri (str uri "index.html"))
          request)))))

(defn app []
  (-> (constantly {:status 404 :headers {} :body "Not found"})
      (wrap-file output-dir {:index-files? false})
      wrap-content-type
      wrap-not-modified
      wrap-index))

(defn -main [& args]
  (if (= (first args) "check-api")
    (let [manifest (api/load-manifest (second args))]
      (println "API manifest valid:"
               (count (:namespaces manifest)) "namespaces,"
               (count (:classes manifest)) "classes"))
    (do
      (generate!)
      (if (= (first args) "build")
        (println "Site generated in" output-dir)
        (let [port (Integer/parseInt (or (first args) "3000"))]
          (println (str "Site generated. Starting server at http://localhost:" port))
          (jetty/run-jetty (app) {:port port :join? true}))))))

(comment
  (generate!))
