(ns site.llms
  "Builds the machine-readable documentation files served beside llms.txt:
   llms-full.txt (all pages flattened) and llms-versions.txt (first-party
   library tags and SHAs)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [site.util :as util]))

(def site-url "https://jolt-lang.net")

(defn- doc-url [doc-id]
  (str site-url "/docs/" (str/replace doc-id #"\.md$" ".html")))

(defn absolutize-links
  "Rewrite root-relative and page-relative Markdown links to canonical
   https://jolt-lang.net URLs, leaving fragments, mailto, and absolute links
   alone."
  [md]
  (str/replace md #"\]\(([^)\s]+)\)"
               (fn [[whole target]]
                 (cond
                   (re-find #"^(https?://|mailto:|#)" target) whole
                   (str/starts-with? target "/") (str "](" site-url target ")")
                   :else (str "](" site-url "/docs/" target ")")))))

(defn- strip-leading-h1 [md]
  (str/replace md #"\A# [^\n]*\n+" ""))

(defn render-full
  "Markdown for llms-full.txt: each page in order under its registry title,
   with its canonical URL and links absolutized."
  [pages]
  (let [sections
        (for [{:keys [doc-id url title content]} pages]
          (str "# " title "\n\n"
               "Source: " (if url (str site-url url) (doc-url doc-id)) "\n\n"
               (str/trim (absolutize-links (strip-leading-h1 content)))
               "\n"))]
    (str "# Jolt full documentation\n\n"
         "> Every documentation page from " site-url "/llms.txt, flattened into one\n"
         "> Markdown file. Links point at the canonical " site-url " pages.\n\n"
         (str/join "\n---\n\n" sections))))

(defn full-document
  "Reads every registered page and appends generated pages to llms-full.txt."
  ([docpages]
   (full-document docpages []))
  ([docpages extra-pages]
   (render-full
     (concat
       (for [[doc-id title _] docpages]
         {:doc-id doc-id
          :title title
          :content (util/slurp-resource (str "md/" doc-id))})
       extra-pages))))

(defn parse-library-repos
  "The first-party library entries from the Jolt libraries section of
   libraries.md, as [{:name ... :repo ...}]."
  [md]
  (->> (str/split-lines md)
       (drop-while #(not= "## Jolt libraries" %))
       rest
       (take-while #(not (str/starts-with? % "## ")))
       (keep (fn [line]
               (when-let [[_ name repo]
                          (re-find #"^- \*\*\[([^\]]+)\]\(https://github\.com/jolt-lang/([^)/]+)\)\*\*" line)]
                 {:name name :repo repo})))
       vec))

(defn parse-tags
  "Parse `git ls-remote --tags` output into [{:tag ... :sha ...}], using the
   peeled commit SHA when an annotated tag has one."
  [out]
  (let [refs (keep (fn [line]
                     (when-let [[_ sha ref]
                                (re-matches #"([0-9a-f]+)\s+refs/tags/(.+)" (str/trim line))]
                       {:sha sha :ref ref}))
                   (str/split-lines out))
        peeled (into {}
                     (keep (fn [{:keys [sha ref]}]
                             (when (str/ends-with? ref "^{}")
                               [(subs ref 0 (- (count ref) 3)) sha])))
                     refs)
        plain (keep (fn [{:keys [sha ref]}]
                      (when-not (str/ends-with? ref "^{}")
                        {:tag ref :sha sha}))
                    refs)]
    (mapv (fn [{:keys [tag sha]}] {:tag tag :sha (get peeled tag sha)}) plain)))

(defn- version-key [tag]
  (when-let [[_ major minor patch]
             (re-matches #"v?(\d+)\.(\d+)\.(\d+)" tag)]
    [(parse-long major) (parse-long minor) (parse-long patch)]))

(defn latest-version
  "The highest numeric-release tag among parsed tag entries, or nil."
  [tags]
  (->> tags
       (filter #(version-key (:tag %)))
       (sort-by #(version-key (:tag %)))
       last))

(defn- run-cmd
  "Run a process and return {:exit code :out stdout+stderr}. Uses ProcessBuilder
   directly so no Clojure agent pool is started (clojure.java.shell/sh would
   keep the JVM alive for 60s after the build exits)."
  [args]
  (let [pb (doto (ProcessBuilder. (into-array String args))
             (.redirectErrorStream true))
        _  (doto (.environment pb)
             (.put "GIT_TERMINAL_PROMPT" "0"))
        p  (.start pb)]
    (with-open [r (io/reader (.getInputStream p))]
      (let [out (slurp r)]
        {:exit (.waitFor p)
         :out out}))))

(defn- ls-remote-tags [url]
  (let [{:keys [exit out]}
        (run-cmd ["git" "-c" "http.lowSpeedLimit=1000" "-c" "http.lowSpeedTime=5"
                  "ls-remote" "--tags" url])]
    (when (zero? exit)
      (parse-tags out))))

(defn fetch-versions
  "Resolve the latest release tag and full SHA for each repo from GitHub.
   Returns nil when any repository cannot be queried, so the caller can keep
   the checked-in fallback file."
  [repos]
  (let [results (mapv
                  (fn [{:keys [name repo]}]
                    (let [url (str "https://github.com/jolt-lang/" repo ".git")]
                      (when-let [latest (latest-version (ls-remote-tags url))]
                        (assoc latest :name name :repo repo))))
                  repos)]
    (when (and (seq repos) (every? some? results))
      results)))

(defn render-versions
  "Markdown for llms-versions.txt from [{:name :repo :tag :sha}] entries."
  [entries]
  (str "# Jolt first-party library versions\n\n"
       "Latest release tag and full commit SHA for each first-party library in\n"
       site-url "/docs/libraries.html. Resolved from the library's GitHub repository.\n\n"
       "Pin one as a git dependency with the tag and full SHA:\n\n"
       "  {:git/url \"https://github.com/jolt-lang/<repo>\"\n"
       "   :git/tag \"<tag>\"\n"
       "   :git/sha \"<full-sha>\"}\n\n"
       "| Library | Tag | SHA | Repository |\n"
       "| --- | --- | --- | --- |\n"
       (str/join "\n"
                 (for [{:keys [name repo tag sha]} entries]
                   (str "| " name " | " tag " | `" sha "` | "
                        "https://github.com/jolt-lang/" repo " |")))
       "\n"))

(defn versions-document
  "Fresh llms-versions.txt content, or nil if the GitHub lookup fails."
  []
  (let [repos (parse-library-repos (slurp (io/resource "md/libraries.md")))]
    (when-let [entries (fetch-versions repos)]
      (render-versions entries))))
