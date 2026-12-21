(ns site.llms-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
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
      (is (str/includes? txt "llms-versions.txt")))))
