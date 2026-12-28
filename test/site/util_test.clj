(ns site.util-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [site.util :as util]))

(deftest markdown-renders-gfm-and-site-code-classes
  (let [html (util/markdown->html
               (str "# Title\n\nSome **bold** and `code`.\n\n"
                    "| a | b |\n|---|:-:|\n| 1 | 2 |\n\n"
                    "```clojure\n(+ 1 2)\n```\n"))]
    (is (str/includes? html "<strong>bold</strong>"))
    (is (str/includes? html "<code>code</code>"))
    (is (str/includes? html "<table>"))
    (is (str/includes? html "<th align=\"center\">b</th>"))
    (is (str/includes? html "<pre><code class=\"clojure\">(+ 1 2)"))
    (is (not (str/includes? html "language-clojure")))))

(deftest heading-ids-keep-the-existing-anchors
  (testing "plain headings keep markdown-clj's URL-encoded underscore anchor"
    (is (str/includes? (util/markdown->html "## What's supported\n")
                       "<h2 id=\"what%27s_supported\">What's supported</h2>"))
    (is (str/includes? (util/markdown->html "## Let*: since 1.0\n")
                       "<h2 id=\"let*%3A_since_1.0\">Let*: since 1.0</h2>"))
    (is (str/includes? (util/markdown->html "## What \"provably wrong\" means\n")
                       "<h2 id=\"what_%22provably_wrong%22_means\">"))
    (is (str/includes?
          (util/markdown->html "## Collection return types & laziness (cross-cutting)\n")
          "<h2 id=\"collection_return_types_%26_laziness_%28cross-cutting%29\">")))
  (testing "headings with inline markup use the slug of the plain text"
    (is (str/includes?
          (util/markdown->html "## Closed-world builds and `:allow-dynamic`\n")
          "<h2 id=\"closed_world_builds_and_allow_dynamic\">")))
  (testing "numeric entities markdown-clj put in inline code stay in the id"
    (is (str/includes?
          (util/markdown->html "## Data-reader overrides: `data_readers.jolt`\n")
          "<h2 id=\"data_reader_overrides_data_95_readers_jolt\">"))
    (is (str/includes?
          (util/markdown->html "## The `java.*` shims are not the JVM\n")
          "<h2 id=\"the_java_42_shims_are_not_the_jvm\">"))))

(deftest generate-toc-nests-h3-under-its-h2
  (is (= (str "<ol class=\"contents\">"
              "<li><a href=\"#alpha\">Alpha</a>"
              "<ol><li><a href=\"#sub\">Sub</a></li></ol></li>"
              "<li><a href=\"#beta\">Beta</a></li>"
              "</ol>")
         (util/generate-toc
           (str "<h2 id=\"alpha\">Alpha</h2>"
                "<h3 id=\"sub\">Sub</h3>"
                "<h2 id=\"beta\">Beta</h2>"))))
  (is (nil? (util/generate-toc nil))))

(deftest parse-doc-keeps-existing-anchors
  (let [html (util/parse-doc "building-and-deps.md")]
    (is (str/includes? html "<h3 id=\"what%27s_supported\">"))
    (is (str/includes? html "<h3 id=\"closed_world_builds_and_allow_dynamic\">"))
    (is (str/includes? html "<h3 id=\"deps.edn_build_options\">"))))
