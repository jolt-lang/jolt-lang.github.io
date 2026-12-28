(ns site.search-test
  (:require [jolt.time]
            [clojure.data.json :as json]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hiccup.core :as hiccup]
            [site.api :as api]
            [site.api-render :as render]
            [site.search :as search]))

(def sample-html
  "<p>Jolt is a Clojure dialect hosted on Scheme.</p>
   <h2 id=\"getting-started\">Getting Started</h2>
   <p>Install with <code>brew install jolt</code> and run the REPL.</p>
   <h2 id=\"ffi\">Calling <code>C</code> Libraries</h2>
   <p>Use <code>defcfn</code> to bind a C function.</p>
   <pre><code class=\"language-clojure\">(defcfn printf)</code></pre>
   <h3 id=\"ffi-arenas\">Arenas</h3>
   <p>Allocate through an arena.</p>")

(deftest doc-sections-splits-on-h2
  (let [sections (search/doc-sections "getting-started.md" "Getting Started" sample-html)]
    (is (= 4 (count sections)))
    (let [{:keys [title heading href text]} (first sections)]
      (is (= "Getting Started" title))
      (is (= "Getting Started" heading))
      (is (= "/docs/getting-started.html" href))
      (is (= "Jolt is a Clojure dialect hosted on Scheme." text)))
    (let [{:keys [heading href text]} (second sections)]
      (is (= "Getting Started" heading))
      (is (= "/docs/getting-started.html#getting-started" href))
      (is (= "Install with brew install jolt and run the REPL." text)))))

(deftest doc-sections-strips-inline-markup-in-headings
  (let [sections (search/doc-sections "getting-started.md" "Getting Started" sample-html)
        {:keys [heading href text]} (nth sections 2)]
    (is (= "Calling C Libraries" heading))
    (is (= "/docs/getting-started.html#ffi" href))
    (is (re-find #"\(defcfn printf\)" text))
    (is (not (re-find #"<code>" text)))))

(deftest doc-sections-nests-h3-under-parent-h2
  (let [sections (search/doc-sections "getting-started.md" "Getting Started" sample-html)
        {:keys [heading href text]} (last sections)]
    (is (= "Calling C Libraries > Arenas" heading))
    (is (= "/docs/getting-started.html#ffi-arenas" href))
    (is (= "Allocate through an arena." text))))

(deftest build-documents-emits-flat-json-array
  (let [docs {:topics []
              :docs-by-topic {"getting-started.md" "Getting Started"
                              "fibers.md" "Fibers"}
              "getting-started.md" {:content sample-html}
              "fibers.md"
              {:content "<h2 id=\"overview\">Overview</h2><p>Fibers are lightweight concurrency.</p>"}}
        documents (json/read-str (search/build-documents docs))]
    (is (vector? documents))
    (is (= 6 (count documents)))
    (is (every? #(set/subset? #{"title" "heading" "href" "text"} (set (keys %)))
                documents))
    (is (= (mapv #(% "href") documents)
           (mapv #(% "href") (sort-by #(% "href") documents)))
        "document order is deterministic (sorted by href)")
    (let [overview (some #(when (= "/docs/fibers.html#overview" (% "href")) %)
                         documents)]
      (is (= "Fibers" (overview "title")))
      (is (= "Overview" (overview "heading")))
      (is (= "Fibers are lightweight concurrency." (overview "text"))))))

(deftest doc-sections-always-has-a-page-entry
  (testing "a page that opens with a heading still gets an entry linking to its top"
    (let [sections (search/doc-sections "fibers.md" "Fibers"
                                        "<h2 id=\"overview\">Overview</h2><p>Fibers are lightweight.</p>")
          {:keys [title heading href text]} (first sections)]
      (is (= 2 (count sections)))
      (is (= "Fibers" title))
      (is (= "Fibers" heading))
      (is (= "/docs/fibers.html" href))
      (is (= "" text)))))

(def api-manifest (api/load-manifest "test/fixtures/jolt-api.edn"))

(defn api-content [url]
  (->> (render/pages api-manifest)
       (filter #(= url (first %)))
       first
       (#(nth % 2))
       :content))

(deftest page-sections-indexes-api-urls-and-anchors
  (let [page-sections (ns-resolve 'site.search 'page-sections)
        namespace-url "/api/clojure/clojure.string.html"
        class-url "/api/java/java.util/ArrayList.html"
        namespace-sections (when page-sections
                             (page-sections "clojure.string" namespace-url
                                            (api-content namespace-url)))
        class-sections (when page-sections
                         (page-sections "java.util.ArrayList" class-url
                                        (api-content class-url)))]
    (is (ifn? page-sections) "page-sections is the URL-generic public interface")
    (is (some #(= "/api/clojure/clojure.string.html#join" (:href %))
              namespace-sections))
    (is (some #(= "/api/java/java.util/ArrayList.html#instance-methods" (:href %))
              class-sections))))

(deftest api-sections-have-stable-unique-hrefs
  (let [namespace-url "/api/clojure/clojure.string.html"
        class-url "/api/java/java.util/ArrayList.html"
        namespace-sections (search/page-sections "clojure.string" namespace-url
                                                 (api-content namespace-url))
        class-sections (search/page-sections "java.util.ArrayList" class-url
                                             (api-content class-url))
        namespace-hrefs (mapv :href namespace-sections)
        class-hrefs (mapv :href class-sections)]
    (is (some #(= "/api/clojure/clojure.string.html#public-vars" %) namespace-hrefs))
    (is (some #(= "/api/java/java.util/ArrayList.html#type-hierarchy" %) class-hrefs))
    (is (some #(= "/api/java/java.util/ArrayList.html#jolt-extensions" %) class-hrefs))
    (is (some #(= "/api/java/java.util/ArrayList.html#method-remove" %) class-hrefs))
    (is (some #(re-find #"/api/java/java.util/ArrayList.html#extension-add--[0-9a-f]{12}$" %)
              class-hrefs))
    (is (= (count namespace-hrefs) (count (distinct namespace-hrefs))))
    (is (= (count class-hrefs) (count (distinct class-hrefs))))))

(deftest markdown-docstring-headings-have-unique-search-targets
  (let [namespace-entry (assoc (first (:namespaces api-manifest))
                               :doc "Intro\n\n## Two tiers\n\nFirst.\n\n## Two tiers\n\nSecond.")
        html (hiccup/html (render/namespace-content namespace-entry))
        sections (search/page-sections "jolt.reader" "/api/clojure/jolt.reader.html" html)
        hrefs (mapv :href sections)]
    (is (= 5 (count sections)))
    (is (= (count hrefs) (count (distinct hrefs))))
    (doseq [href hrefs
            :let [[_ id] (re-find #"#(.+)$" href)]
            :when id]
      (is (str/includes? html (str "id=\"" id "\""))))))

(deftest markdown-heading-ids-distinguish-normalized-var-names
  (let [vars (mapv (fn [name]
                     {:name name
                      :arglists []
                      :doc "## Usage\n\nUse this var."
                      :macro false
                      :dynamic false})
                   ["foo?" "foo!"])
        namespace-entry (assoc (first (:namespaces api-manifest)) :doc nil :vars vars)
        render-page #(hiccup/html (render/namespace-content namespace-entry))
        html (render-page)
        heading-ids (mapv second (re-seq #"id=\"(foo-[^\"]*-heading-1)\"" html))
        hrefs (mapv :href (search/page-sections "example.core" "/api/clojure/example.core.html" html))]
    (is (= 2 (count heading-ids)))
    (is (= 2 (count (distinct heading-ids))))
    (is (every? #(re-matches #"foo--doc-[0-9a-f]{12}-heading-1" %) heading-ids))
    (is (= heading-ids
           (mapv second (re-seq #"id=\"(foo-[^\"]*-heading-1)\"" (render-page)))))
    (is (= (count hrefs) (count (distinct hrefs))))))

(deftest extension-group-ids-distinguish-normalized-member-names
  (let [array-list (second (:classes api-manifest))
        extension (first (:extensions array-list))
        entry (assoc array-list :extensions
                     [(assoc extension :name "add!")
                      (assoc extension :name "add?")])
        coverage (filter #(= "java.util.ArrayList" (:class %)) (:coverage api-manifest))
        render-page #(hiccup/html (render/class-content entry coverage))
        html (render-page)
        group-ids (mapv second (re-seq #"<section class=\"api-method-group\" id=\"(extension-add-[^\"]*)\"" html))
        hrefs (mapv :href (search/page-sections "java.util.ArrayList"
                                                "/api/java/java.util/ArrayList.html" html))]
    (is (= 2 (count group-ids)))
    (is (= 2 (count (distinct group-ids))))
    (is (every? #(re-matches #"extension-add--[0-9a-f]{12}" %) group-ids))
    (is (= group-ids
           (mapv second (re-seq #"<section class=\"api-method-group\" id=\"(extension-add-[^\"]*)\""
                                (render-page)))))
    (is (= (count hrefs) (count (distinct hrefs))))))

(deftest build-documents-merges-and-sorts-api-records
  (let [docs {:topics []
              :docs-by-topic {"getting-started.md" "Getting Started"}
              "getting-started.md" {:content sample-html}}
        extra [{:title "java.util.ArrayList"
                :heading "Instance methods"
                :href "/api/java/java.util/ArrayList.html#instance-methods"
                :text "remove exact signature"}]
        output (try
                 (search/build-documents docs extra)
                 (catch clojure.lang.ArityException _ nil))
        documents (when output (json/read-str output))]
    (is output "build-documents accepts additional API search records")
    (is (= extra (when output
                   (json/read-str (search/build-documents {} extra)
                                  :key-fn keyword))))
    (is (= ["/api/java/java.util/ArrayList.html#instance-methods"
            "/docs/getting-started.html"
            "/docs/getting-started.html#ffi"
            "/docs/getting-started.html#ffi-arenas"
            "/docs/getting-started.html#getting-started"]
           (mapv #(% "href") documents)))
    (when output
      (is (= output (search/build-documents docs extra))))))
