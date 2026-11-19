(ns stream-error-surfacing.test
  "A provider's stream error must reach the user.

   The AI SDK puts the real failure in the stream as an `error` part and then,
   if no step completed, rejects `.text` with the generic \"No output generated.
   Check the stream for errors.\" nyma had no mapping for that chunk type, so it
   was emitted under a nil event name nobody listens to, and every failure — a
   bad model id, a missing key, an unreachable host — arrived as the same
   sentence telling the user to check a stream they cannot see.

   Measured while chasing it: `-p` reported that sentence for three different
   underlying causes on two providers."
  (:require ["bun:test" :refer [describe it expect]]
            ["ai/test" :refer [MockLanguageModelV4 convertArrayToReadableStream]]
            [agent.loop :refer [run stream-error-message]]
            [test-util.agent-harness :refer [make-test-agent]]))

;;; ─── the pure half ──────────────────────────────────────────

(describe "stream-error-message"
          (fn []
            (it "reads an Error in the error part"
                (fn []
                  (-> (expect (stream-error-message #js {:type "error" :error (js/Error. "boom")}))
                      (.toBe "boom"))))

            (it "reads a provider's nested {error:{message}}"
                (fn []
                  (-> (expect (stream-error-message
                               #js {:type "error" :error #js {:error #js {:message "Unknown Model"}}}))
                      (.toBe "Unknown Model"))))

            (it "reads a bare string"
                (fn []
                  (-> (expect (stream-error-message #js {:type "error" :error "rate limited"}))
                      (.toBe "rate limited"))))

            (it "falls back to JSON rather than losing the error"
                (fn []
                  ;; Whatever shape a provider invents, the user gets something.
                  (-> (expect (stream-error-message #js {:type "error" :error #js {:code 429}}))
                      (.toContain "429"))))

            (it "is nil when there is no error to report"
                (fn []
                  (-> (expect (stream-error-message #js {:type "error" :error nil})) (.toBeNil))))))

;;; ─── end to end through run ─────────────────────────────────

(defn- error-only-model
  "A model whose stream carries one error part and no step — the exact shape
   that produced the generic message."
  [message]
  (new MockLanguageModelV4
       #js {:doStream (fn [_]
                        (js/Promise.resolve
                         #js {:stream (convertArrayToReadableStream
                                       #js [#js {:type "error" :error (js/Error. message)}])}))}))

(defn ^:async t-run-surfaces-the-stream-error []
  (let [agent (make-test-agent)
        seen  (atom nil)]
    (set! (.-model (:config agent)) (error-only-model "Unknown Model, please check the model code."))
    ((:on (:events agent)) "provider_error" (fn [d] (reset! seen (.-message d))))
    (let [msg (try
                (js-await (run agent "say ok"))
                nil
                (catch :default e (str (.-message e))))]
      ;; The thrown error names the cause, not just the SDK's sentence.
      (-> (expect (str msg)) (.toContain "Unknown Model"))
      ;; the SDK's generic half is dropped, not prefixed
      (-> (expect (str msg)) (.not.toContain "No output generated"))
      ;; …and the same fact reached the bus, where escalate's failover reads it.
      (-> (expect (str @seen)) (.toContain "Unknown Model")))))

(describe "run surfaces a stream error"
          (fn []
            (it "names the provider's message instead of 'No output generated'"
                t-run-surfaces-the-stream-error)))

(defn ^:async t-final-attempt-still-reported []
  ;; The emit was gated on the attempt count, so when a handler kept asking to
  ;; retry, the LAST attempt's failure reached no listener at all.
  (let [agent (make-test-agent)
        seen  (atom [])]
    (set! (.-model (:config agent)) (error-only-model "upstream overloaded"))
    ((:on (:events agent)) "provider_error"
                           (fn [d] (swap! seen conj (boolean (.-final d))) #js {:retry true}))
    (try (js-await (run agent "say ok")) (catch :default _ nil))
    ;; every attempt was reported, and the last one said it was final
    (-> (expect (count @seen)) (.toBe 3))
    (-> (expect (last @seen)) (.toBe true))
    (-> (expect (first @seen)) (.toBe false))))

(defn ^:async t-no-retry-after-a-tool-ran []
  ;; A retry restarts the pass from its opening messages, so a fallback model
  ;; would run the same commands again.
  (let [agent (make-test-agent)
        calls (atom 0)
        seen  (atom [])
        tool-step #js [#js {:type "tool-call" :toolCallId "c1" :toolName "think"
                            :input "{\"thought\":\"x\"}"}
                       #js {:type "finish" :finishReason #js {:unified "tool-calls" :raw "tool-calls"}
                            :usage #js {:inputTokens #js {:total 1} :outputTokens #js {:total 1}}}]
        fail-step #js [#js {:type "error" :error (js/Error. "upstream overloaded")}]]
    (set! (.-model (:config agent))
          (new MockLanguageModelV4
               #js {:doStream (fn [_]
                                (swap! calls inc)
                                (js/Promise.resolve
                                 #js {:stream (convertArrayToReadableStream
                                               (if (= 1 @calls) tool-step fail-step))}))}))
    ((:on (:events agent)) "provider_error"
                           (fn [d] (swap! seen conj (boolean (.-final d))) #js {:retry true}))
    (try (js-await (run agent "say ok")) (catch :default _ nil))
    (-> (expect @calls) (.toBe 2))
    (-> (expect (vec @seen)) (.toEqual (clj->js [true])))))

(describe "provider_error on stream errors"
          (fn [] (it "fires on every attempt, the last marked final" t-final-attempt-still-reported)
            (it "is not retried once a tool has run" t-no-retry-after-a-tool-ran)))
