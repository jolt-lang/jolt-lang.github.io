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
    [site.api :as api]
    [site.api-render :as api-render]
    [site.llms :as llms]
    [site.search :as search]))

(parser/set-resource-path! (io/resource "templates"))

(def output-dir "docs")

(defn- strip-trailing-whitespace [content]
  (string/replace content #"(?m)[ \t]+$" ""))

(defn render-page [[url template params]]
  (let [path (str output-dir url)
        content (parser/render-file (str template)
                                    (assoc params
                                           :page template
                                           :canonical (string/replace url #"index\.html$" "")))]
    (fs/create-dirs (fs/parent path))
    (spit path (cond-> content
                 (string/starts-with? url "/api/") strip-trailing-whitespace))))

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

(defn api-search-documents
  "Search records for the API pages. The browser indexes all of them on the
   first search, so sections with nothing to find are left out: headings with
   no text of their own, and the coverage table, whose rows repeat the class
   pages. A class page's heading is its simple name, because the search
   tokenizer keeps java.util.ArrayList whole."
  [api-pages]
  (mapcat (fn [[url _ {:keys [title content]}]]
            (let [[page & sections] (search/page-sections title url content)]
              (cond
                (= url "/api/java/coverage.html")
                [(assoc page :text "")]

                (re-find #"^/api/java/.+/(?!index\.html$)[^/]+\.html$" url)
                (cons (assoc page :heading (subs title (inc (string/last-index-of title "."))))
                      (remove (comp string/blank? :text) sections))

                :else
                (cons page (remove (comp string/blank? :text) sections)))))
          api-pages))

(defn generate!
  "Builds the site into output-dir. The manifest is loaded and rendered before
   the old output is deleted, so a bad manifest leaves it in place."
  []
  (let [manifest (api/load-manifest
                   (or (System/getenv "JOLT_API_MANIFEST") api/latest-stable-url))
        docs (util/generate-docs)
        api-pages (api-render/pages manifest)]
    (when (fs/exists? output-dir)
      (fs/delete-tree output-dir))
    (fs/copy-tree "resources/static" output-dir {:replace-existing true})
    (spit (str output-dir "/search-documents.json")
          (search/build-documents docs (api-search-documents api-pages)))
    (spit (str output-dir "/llms-full.txt")
          (strip-trailing-whitespace
            (llms/full-document (util/load-doc-pages)
                                (api-render/llms-pages manifest))))
    (api/write-manifest! manifest (str output-dir "/api/jolt-api.edn"))
    (when-let [versions (llms/versions-document)]
      (spit (str output-dir "/llms-versions.txt") versions))
    (doseq [page (concat (pages docs) api-pages)]
      (render-page page))))

(defn check-api
  "Validates the manifest at `source`, a path or URL. Throws when it is
   invalid, which makes `jolt run check-api` exit non-zero."
  [source]
  (when (string/blank? source)
    (throw (ex-info "usage: jolt run check-api <path or URL of jolt-api.edn>" {})))
  (let [manifest (api/load-manifest source)]
    (println "API manifest valid:"
             (count (:namespaces manifest)) "namespaces,"
             (count (:classes manifest)) "classes")))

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
