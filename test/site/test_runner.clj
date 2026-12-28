(ns site.test-runner
  (:require [jolt.time]
            [clojure.test :as t]
            [site.api-render-test]
            [site.api-test]
            [site.llms-test]
            [site.search-test]
            [site.templates-test]
            [site.util-test]))

(def namespaces
  '[site.api-render-test
    site.api-test
    site.llms-test
    site.search-test
    site.templates-test
    site.util-test])

(defn -main [& _]
  (let [{:keys [fail error]} (apply t/run-tests namespaces)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
