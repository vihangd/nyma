(ns bundle-eval.test
  "The bundled cli must evaluate.

   `bun build` can emit a module graph that the unbundled dist never shows:
   with `ai` >= 7.0.169 (which imports `zod/v4/mini`) next to the lazily
   imported MCP SDK, Bun 1.4.5 wraps zod-mini in a lazy init that `ai`'s module
   body never calls, so the standalone binary died at load with `undefined is
   not a constructor` while every test here passed (oven-sh/bun#31586 class).
   The release smoke caught it only at tag time. Bundling without --compile and
   importing the result catches it on every run."
  (:require ["bun:test" :refer [describe it expect]]
            ["node:fs" :as fs]
            ["node:os" :as os]
            ["node:path" :as path]))

(defn ^:async test-bundle-evaluates []
  (let [dir (fs/mkdtempSync (path/join (os/tmpdir) "nyma-bundle-eval-"))]
    (try
      (let [r (js-await (js/Bun.build #js {:entrypoints #js [(path/join (js/process.cwd) "dist/agent/cli.mjs")]
                                           :target "bun" :format "esm" :outdir dir}))
            _ (-> (expect (.-success r)) (.toBe true))
            ;; A child process: the cli's module body registers process-wide
            ;; state this test runner should not inherit.
            p (js/Bun.spawn #js ["bun" "-e" (str "await import(" (js/JSON.stringify (path/join dir "cli.js")) ")")]
                            #js {:stdout "pipe" :stderr "pipe"})
            code (js-await (.-exited p))
            err  (js-await (.text (js/Response. (.-stderr p))))]
        (-> (expect err) (.not.toContain "Error"))
        (-> (expect code) (.toBe 0)))
      (finally (fs/rmSync dir #js {:recursive true :force true})))))

(describe "bundle-eval"
          (fn []
            (it "the bundled cli loads" test-bundle-evaluates 60000)))
