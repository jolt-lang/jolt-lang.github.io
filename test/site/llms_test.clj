(ns site.llms-test
  (:require [jolt.time]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [site.api :as api]
            [site.api-render :as render]
            [site.llms :as llms]))

(deftest absolutize-links-makes-links-absolute
  (testing "root-relative and page-relative links point at the canonical site"
    (is (= "[Host Interop](https://jolt-lang.net/docs/host-interop.html#x)"
           (llms/absolutize-links "[Host Interop](/docs/host-interop.html#x)")))
    (is (= "[Building](https://jolt-lang.net/docs/building-and-deps.html#b)"
           (llms/absolutize-links "[Building](building-and-deps.html#b)")))
    (is (= "[Full](https://jolt-lang.net/llms-full.txt)"
           (llms/absolutize-links "[Full](/llms-full.txt)"))))
  (testing "absolute, fragment, and mailto links are left alone"
    (let [links "[x](https://example.com/a) [y](#anchor) [z](mailto:a@b.c)"]
      (is (= links (llms/absolutize-links links))))))

(deftest full-document-flattens-pages-in-order
  (let [out (llms/render-full [{:doc-id "first.md"
                                :title "First Page"
                                :content "# First\n\nSee [Second](/docs/second.html).\n"}
                               {:doc-id "second.md"
                                :title "Second Page"
                                :content "Body without a heading.\n"}])]
    (is (str/starts-with? out "# Jolt full documentation"))
    (is (< (str/index-of out "# First Page")
           (str/index-of out "# Second Page")))
    (is (< (str/index-of out "# First Page")
           (str/index-of out "See [Second]"))
        "page content follows its title")
    (is (str/includes? out "https://jolt-lang.net/docs/first.html"))
    (is (str/includes? out "See [Second](https://jolt-lang.net/docs/second.html)."))
    (is (not (str/includes? out "See [Second](/docs/second.html)")))
    (is (str/includes? out "Body without a heading."))
    (is (not (str/includes? out "# First\n"))
        "a leading H1 is replaced by the registry title, not duplicated")))

(deftest latest-version-uses-semver-order
  (is (= "v0.13.10"
         (:tag (llms/latest-version [{:tag "v0.9.1" :sha "a"}
                                     {:tag "v0.13.2" :sha "b"}
                                     {:tag "v0.13.10" :sha "c"}]))))
  (is (= "v0.10.0"
         (:tag (llms/latest-version [{:tag "v0.9.0" :sha "a"}
                                     {:tag "v0.10.0" :sha "b"}]))))
  (is (= "v0.7.0"
         (:tag (llms/latest-version [{:tag "v0.7.0" :sha "a"}
                                     {:tag "nightly" :sha "b"}]))))
  (is (nil? (llms/latest-version [])))
  (is (nil? (llms/latest-version [{:tag "nightly" :sha "a"}]))))

(deftest parse-tags-prefers-peeled-commit-for-annotated-tags
  (let [out (str "aaa\trefs/tags/v0.1.0\n"
                 "bbb\trefs/tags/v0.1.0^{}\n"
                 "ccc\trefs/tags/v0.2.0\n")]
    (is (= [{:tag "v0.1.0" :sha "bbb"}
            {:tag "v0.2.0" :sha "ccc"}]
           (llms/parse-tags out)))))

(deftest library-repos-reads-the-first-party-catalog
  (let [md (str "Intro\n\n## Jolt libraries\n\n"
                "- **[db](https://github.com/jolt-lang/db)**: Postgres and SQLite.\n"
                "- **[ring-chez-adapter](https://github.com/jolt-lang/ring-chez-adapter)**: HTTP.\n\n"
                "## Community libraries\n\n"
                "- **[x](https://github.com/jolt-lang/examples)**: not a library.\n")
        repos (llms/parse-library-repos md)]
    (is (= [{:name "db" :repo "db"}
            {:name "ring-chez-adapter" :repo "ring-chez-adapter"}]
           repos))))

(deftest versions-document-lists-tags-and-shas
  (let [out (llms/render-versions [{:name "db" :repo "db" :tag "v0.6.3" :sha "67619"}])]
    (is (str/includes? out "| db | v0.6.3 | `67619` | https://github.com/jolt-lang/db |"))
    (is (str/includes? out ":git/tag"))
    (is (str/includes? out ":git/sha"))))

(deftest llms-index-covers-ecosystem-delta-and-supporting-files
  (let [txt (slurp "resources/static/llms.txt")]
    (testing "ecosystem-level delta sits beside the language-level no-JVM note"
      (is (str/includes? txt "java.io.InputStream"))
      (is (str/includes? txt ":jolt/provides"))
      (is (str/includes? txt "ring-chez-adapter"))
      (is (str/includes? txt "host-class provider")))
    (testing "all documentation links use the canonical jolt-lang.net host"
      (is (not (str/includes? txt "jolt-lang.github.io"))))
    (testing "supporting entry points are discoverable"
      (is (str/includes? txt "jolt-lang/examples"))
      (is (str/includes? txt "llms-full.txt"))
      (is (str/includes? txt "llms-versions.txt"))
      (is (str/includes? txt "[Generated API reference](https://jolt-lang.net/api/)"))
      (is (str/includes? txt "[Raw API manifest](https://jolt-lang.net/api/jolt-api.edn)")))))

(deftest render-full-prefers-explicit-page-urls
  (let [out (llms/render-full [{:doc-id "wrong.md"
                                :url "/api/clojure/clojure.string.html"
                                :title "clojure.string"
                                :content "String utilities."}])]
    (is (str/includes? out "Source: https://jolt-lang.net/api/clojure/clojure.string.html"))
    (is (not (str/includes? out "/docs/wrong.html")))))

(deftest full-document-appends-generated-api-pages
  (let [manifest (api/load-manifest "test/fixtures/jolt-api.edn")
        llms-pages (ns-resolve 'site.api-render 'llms-pages)
        extra-pages (when llms-pages (llms-pages manifest))
        out (try
              (llms/full-document [] extra-pages)
              (catch clojure.lang.ArityException _ ""))]
    (is (ifn? llms-pages) "the API renderer exposes llms-pages")
    (is (str/includes? out "Source: https://jolt-lang.net/api/clojure/clojure.string.html"))
    (is (str/includes? out "Source: https://jolt-lang.net/api/java/java.util/ArrayList.html"))
    (is (str/includes? out "Joins collection items into a string."))
    (is (str/includes? out "remove(int)"))
    (is (str/includes? out "v0.0.0-test"))
    (is (str/includes? out "0123456789abcdef0123456789abcdef01234567"))))

(deftest jolt-only-methods-appear-only-under-llms-extensions
  (let [manifest (api/load-manifest "test/fixtures/jolt-api.edn")
        array-list (second (:classes manifest))
        entry (update array-list :methods conj (first (:extensions array-list)))
        fixture (api/load-manifest (assoc manifest :classes [entry]))
        page (->> (render/llms-pages fixture)
                  (filter #(= "/api/java/java.util/ArrayList.html" (:url %)))
                  first)
        content (:content page)
        extensions-start (str/index-of content "## Jolt extensions")
        official-content (if extensions-start (subs content 0 extensions-start) content)
        extension-content (if extensions-start (subs content extensions-start) "")]
    (is extensions-start)
    (is (not (str/includes? official-content "### `add!`")))
    (is (str/includes? extension-content "### `add!`"))
    (is (= 1 (count (re-seq #"### `add!`" content))))))
