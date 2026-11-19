(ns agent.extensions.custom-provider-relay.index
  "Register any OpenAI- or Anthropic-compatible gateway as a provider, without
   writing code.

   A gateway (relay, proxy, LLM gateway) fronts OTHER vendors' models under
   those vendors' own ids. That is about WHAT IT SERVES, not where it lives: a
   proxy on localhost is still a gateway, and `baseUrl` is passed through
   verbatim — nothing here requires https or a remote host. The distinction is
   the difference from `custom_provider_local`, which this deliberately does
   not extend:

     - a missing key is a real error here, not something to paper over with a
       placeholder — a gateway answers a dummy key with an opaque 401;
     - its prices are its own, so its models must not inherit the first-party
       rate for the same model id (see agent.pricing/unpriced-providers);
     - its catalogue is large and changes without notice, so the model list is
       discovered from `/v1/models` rather than hardcoded.

   Configuration in settings.json:
     {
       \"providers\": [
         {
           \"name\":       \"yunwu\",                  // /model yunwu/<id>
           \"baseUrl\":    \"https://yunwu.ai/v1\",
           \"apiKeyEnv\":  \"YUNWU_API_KEY\",          // or /login yunwu
           \"api\":        \"openai-compatible\",      // or \"anthropic\"
           \"include\":    [\"claude\", \"/^gpt-5/\"],   // allow-list, optional
           \"exclude\":    [\"preview\"],              // subtracted, optional
           \"discover\":   true,                      // GET /v1/models
           \"models\":     [{\"id\": \"...\", \"contextWindow\": 200000}]
         }
       ]
     }

   Presets ship for yunwu (https://yunwu.ai), a New API relay, in both
   protocols. Prompt caching for Claude models works only on the `anthropic`
   variant: the OpenAI-compatible path cannot carry cache_control breakpoints —
   @ai-sdk/openai drops them, and New API's OpenAI→Claude request converter
   discards any that survive."
  (:require ["@ai-sdk/anthropic" :refer [createAnthropic]]
            [clojure.string :as str]
            ["@ai-sdk/openai" :refer [createOpenAI]]
            [agent.debug :as d]
            [agent.providers.model-fetch :as model-fetch]
            [agent.utils.toolcall-rescue :as rescue]
            [agent.utils.credentials :as credentials]
            [agent.utils.data :as data]
            [agent.utils.reasoning-stream :as rs]
            [agent.utils.reasoning-request :as rr]))

;; ── Presets ──────────────────────────────────────────────────
;; Both point at the same base URL. `createAnthropic` appends /messages and
;; `createOpenAI` appends /chat/completions, and New API serves both.
;;
;; The seed lists are deliberately tiny — enough that `/model` is useful before
;; the first discovery call, not an attempt to mirror the catalogue.

(def presets
  ;; Public so tests can pin the shipped entries — notably that velona
  ;; discovery points at the surface carrying windows/prices, and that it is
  ;; same-origin so the key may travel with it.
  ;; yunwu migrated to OpenLux in Aug 2026. Every endpoint on the old host now
  ;; answers 403 with "Your account has been migrated to OpenLux. Please sign in
  ;; at https://api.openlux.ai"; the new host speaks the same New-API dialect
  ;; (same error shape). The provider keeps the `yunwu` name so existing
  ;; settings, credentials and /model specs keep working; only the host moved.
  ;;
  ;; 2026-09: a `yunwu` key DOES authenticate against the new host — /v1/models
  ;; answers 200 for it. This previously said the old key was rejected with a
  ;; 401 "无效的令牌"; that is no longer true, and `credential-fallbacks` is
  ;; what makes one /login cover both names.
  ;;
  ;; Debugging a 429 here: openlux answers an exhausted upstream with
  ;; `429 当前分组上游负载已饱和` ("this group's upstream load is saturated")
  ;; and NO retry-after header. That is capacity, not throttling — retrying
  ;; cannot clear it, and `type` reads `unknown_error` rather than
  ;; `rate_limit_error`, so only the status code identifies it.
  [{:name      "openlux"
    :base-url  "https://api.openlux.ai/v1"
    :api-key-env "OPENLUX_API_KEY"
    :credential-fallbacks ["yunwu"]
    :api       "openai-compatible"
    :discover  true
    ;; yunwu reports `supported_endpoint_types` per model, so we ask for the
    ;; protocols we speak instead of guessing from names. Its catalogue also
    ;; carries image ("mj动作", "wan视频生成"), audio ("语音转文字") and
    ;; retrieval ("rerank") endpoints, plus many entries that declare NO
    ;; endpoint at all and are simply unusable.
    ;;
    ;; Both OpenAI protocols are admitted; create-model-fn picks per model,
    ;; because much of the GPT-5.x line is /responses-only.
    :endpoint-types ["openai" "openai-response"]
    ;; Claude ids are served over both `anthropic` and `openai` here, so they
    ;; would otherwise appear under both providers. Keep them on yunwu-claude:
    ;; that is the only variant where prompt caching works.
    :exclude   ["claude"]
    ;; Alibaba group, 2026-11-16: with thinking on, these two stream their
    ;; reasoning as plain content and close it with a bare </think> (the
    ;; template's opener is never sent). Off, they answer cleanly.
    :think-prefill ["qwen3.5-27b" "qwen3.5-122b-a10b"]
    ;; A multi-group token is routed per request; cheapest first. openlux
    ;; still retries other groups when the cheap one fails.
    :sort      "price"
    :models    [{:id "deepseek-v3.2"}
                ;; Also declares the `anthropic` endpoint — the only DeepSeek id
                ;; here that does — and it genuinely works. Kept on the OpenAI
                ;; side anyway: probing showed cache_control is accepted and
                ;; IGNORED (cache_creation_input_tokens was 0 on every call)
                ;; because caching here is DeepSeek's own automatic prefix cache,
                ;; and `thinking` returns no thinking blocks. Tagging it
                ;; anthropic would only make kv_cache spend breakpoints and
                ;; thinking.cljs attach a parameter, both for nothing.
                ;;
                ;; Caching still works — a cold prefix read 0, the identical
                ;; request next read 7133 with no cache_control sent at all.
                {:id "deepseek-v4-pro" :context-window 1048576}
                {:id "glm-4.7"}
                {:id "gemini-2.5-flash"}
                {:id "gpt-5.2"}]}
   ;; Velona (https://velona.in) — an India-focused gateway: INR billing, UPI
   ;; top-up, no international card. Fronts ~419 models under their vendors'
   ;; own ids, so it is a gateway in exactly this namespace's sense.
   ;;
   ;; Its OpenAI surface (/v1/models) lists ids and NOTHING else — no window,
   ;; no price. The gateway surface carries both, so discovery is pointed
   ;; there. Same origin, so the key still goes with it.
   ;;
   ;; :paid-only, because Velona's free tier is not served here at all: /v1
   ;; answers a zero-priced id with `model_not_supported` and points at the
   ;; native /gateway/v1/inference/run surface, which is a different wire
   ;; format nyma does not speak. Listing them would offer 21 models that
   ;; cannot run. Note the marker is the PRICE, not a `:free` suffix — four of
   ;; them (stealth/ox-alpha, the lyria pair, openrouter/free) carry no suffix.
   ;;
   ;; No :endpoint-types — Velona reports `capabilities` (["streaming","text"],
   ;; plus "moderated" on some), never `supported_endpoint_types`. It does
   ;; report `type`, which is what keeps its image (/images/render) and
   ;; embedding (/inference/embed) models out of the picker.
   {:name      "velona"
    :base-url  "https://velona.in/v1"
    :api-key-env "VELONA_API_KEY"
    :api       "openai-compatible"
    :discover  true
    :catalog-url "https://velona.in/gateway/v1/models"
    :types     ["text"]
    :paid-only true
    :reasoning "velona"
    ;; nemotron here emits a native tool call one turn and prints
    ;; <function=read>…</function> as prose the next. Measured, and the reason a
    ;; run stalls mid-task with the markup rendered as an answer.
    :rescue-parsing true
    ;; Measured: this id reasons its way to "I should use the bash tool" and
    ;; then ends the turn with finish_reason=stop, no tool_calls and no
    ;; content — every agent turn a silent no-op. It is not the model: the
    ;; same request with tool_choice=required calls tools fine, so Velona's
    ;; default `auto` path drops them. Forcing `required` would stop it ever
    ;; answering, so there is no fix from here. Same failure OpenRouter
    ;; documents for this exact id on the wrong backend.
    :exclude   ["qwen/qwen3.6-35b-a3b"]
    ;; Seed: what a user sees before the first discovery lands, or with no key
    ;; at all (discover! needs one). Every id verified against the live API to
    ;; be reachable on /v1 AND to actually emit tool calls — an agent model
    ;; that cannot is worse than absent. Discovery overrides these numbers, so
    ;; drift is self-correcting.
    :models    [{:id "qwen/qwen3.8-27b"                :context-window 1000000 :cost {:input 0.45 :output 3.2}}
                {:id "z-ai/glm-5.3"                    :context-window 1048576 :cost {:input 1.4 :output 4.4}}
                {:id "deepseek/deepseek-v4-pro-0813"   :context-window 1048576 :cost {:input 1.188 :output 3.564}}
                {:id "google/gemini-3.7-flash"         :context-window 1048576 :cost {:input 0.375 :output 1.875}}
                {:id "anthropic/claude-sonnet-5"       :context-window 1000000 :cost {:input 2.0 :output 10.0}}
                {:id "x-ai/grok-4.6"                   :context-window 500000  :cost {:input 2.0 :output 6.0}}
                ;; Cheapest verified agent models here by a wide margin — an
                ;; order of magnitude under the qwen/glm tier on input.
                {:id "nvidia/nemotron-3-nano-30b-a3b"   :context-window 262144  :cost {:input 0.05 :output 0.2}}
                {:id "nvidia/nemotron-3-super-120b-a12b" :context-window 1000000 :cost {:input 0.085 :output 0.4}}]}
   {:name      "openlux-claude"
    :base-url  "https://api.openlux.ai/v1"
    :api-key-env "OPENLUX_API_KEY"
    :credential-fallbacks ["yunwu"]
    ;; Same account as `yunwu`, so one /login covers both.
    :credential-name "openlux"
    ;; No :sort. Measured 2026-11-16 on a 31k-token opus-5-5 prompt: `price`
    ;; picks Claude-Code-1, which wrote the cache on every request and never
    ;; read it (18063 quota each); left to itself openlux picked Kiro, which
    ;; caches on its own (3123 cold, 432 warm).
    :api       "anthropic"
    :discover  true
    ;; Confirmed against a live catalogue: Claude ids there declare
    ;; [anthropic, openai], so /v1/messages is genuinely served.
    :endpoint-types ["anthropic"]
    :models    [{:id "claude-opus-5-5"}
                {:id "claude-opus-5"}
                {:id "claude-sonnet-5-5"}
                {:id "claude-sonnet-5"}
                {:id "claude-haiku-4-5-20251001"}]}
   ;; ── openlux billing groups ──────────────────────────────────
   ;; A New API token belongs to a GROUP, chosen in the dashboard when the
   ;; token is minted (Console → Tokens → Add → 分组). A group is an upstream
   ;; route with its own multiplier: `Kiro-Claude-1` and `Codex-Gpt-1` ride
   ;; the Kiro / Codex subscription CLIs and price the same model ids at a
   ;; twelfth to a sixteenth of the official-route groups (`Anthropic-Claude-1`
   ;; 1.1, `Openai-Gpt-1` 0.588, against 0.088 and 0.037). Not selectable per
   ;; request, so each group is its own provider with its own token:
   ;;
   ;;   /login openlux-kiro      or   OPENLUX_KIRO_API_KEY=…
   ;;   /model openlux-kiro/claude-sonnet-5
   ;;
   ;; `:group` does two things at discovery: prices every model from the
   ;; public pricing sheet (model-fetch/group-costs), and keeps only the ids
   ;; the group serves — a group token's /v1/models lists the whole catalogue,
   ;; and the sheet's `enable_groups` is the only statement of what the token
   ;; will actually get. Deliberately NOT `:credential-name "openlux"` and no
   ;; `yunwu` fallback: a shared token is a token in the wrong group.
   ;;
   ;; Caveats: capacity is the subscription's. The saturation 429 noted on
   ;; `openlux` above is likelier here, and caching / thinking parity with the
   ;; official route is what the upstream CLI happens to pass through.
   ;;
   ;; Seed costs are the sheet as of 2026-11-16 (USD per 1M); discovery
   ;; overwrites them (merge-declared: discovery wins). Live 2026-11-16 on
   ;; Kiro: tool use, thinking + tools and prompt caching all work. The
   ;; upstream injects a Claude Code system prompt (~1.1k tokens, served from
   ;; cache) and reports input_tokens 0, all input as cache read/write.
   {:name      "openlux-kiro"
    :base-url  "https://api.openlux.ai/v1"
    :api-key-env "OPENLUX_KIRO_API_KEY"
    :api       "anthropic"
    :discover  true
    :endpoint-types ["anthropic"]
    :group     "Kiro-Claude-1"
    :models    [{:id "claude-opus-5-5" :context-window 1000000
                 :cost {:input 0.353 :output 1.765 :cache-read 0.018 :cache-write 0.441}}
                {:id "claude-sonnet-5-5" :context-window 1000000
                 :cost {:input 0.176 :output 0.882 :cache-read 0.009 :cache-write 0.221}}
                {:id "claude-opus-5" :context-window 1000000
                 :cost {:input 0.441 :output 2.206 :cache-read 0.044 :cache-write 0.551}}
                {:id "claude-sonnet-5" :context-window 1000000
                 :cost {:input 0.176 :output 0.882 :cache-read 0.018 :cache-write 0.221}}
                {:id "claude-opus-4-8" :context-window 1000000
                 :cost {:input 0.441 :output 2.206 :cache-read 0.044 :cache-write 0.551}}
                {:id "claude-haiku-4-5-20251001" :context-window 200000
                 :cost {:input 0.088 :output 0.441 :cache-read 0.009 :cache-write 0.110}}]}
   {:name      "openlux-codex"
    :base-url  "https://api.openlux.ai/v1"
    :api-key-env "OPENLUX_CODEX_API_KEY"
    :api       "openai-compatible"
    :discover  true
    ;; gpt-5-codex is /responses-only; pick-protocol dispatches per model.
    :endpoint-types ["openai" "openai-response"]
    :group     "Codex-Gpt-1"
    :models    [{:id "gpt-5.6-terra"
                 :cost {:input 0.074 :output 0.441 :cache-read 0.007 :cache-write 0.092}}
                {:id "gpt-5-codex"
                 :cost {:input 0.046 :output 0.368 :cache-read 0.005}}
                {:id "gpt-5.6-sol"
                 :cost {:input 0.184 :output 1.103 :cache-read 0.018 :cache-write 0.230}}]}])

;; ── Settings ─────────────────────────────────────────────────

(defn- entry-get
  "Read `k` from a settings entry that may be a CLJS map, a JS object with
   camelCase keys, or a JS object with kebab-case keys. The `camel` argument
   is kept for the call sites; `data/conf-get` derives every spelling."
  [e _camel kebab]
  (data/conf-get e kebab))

(defn- entry-get-bool
  "`entry-get` for a flag, where a literal `false` is a VALUE and not an
   absence — `data/conf-bool` keeps it. Returns `default` only when the key
   is genuinely absent."
  [e _camel kebab default]
  (data/conf-bool e kebab default))

(defn- ->vec [x]
  (cond
    (nil? x)              []
    (js/Array.isArray x)  (vec x)
    (vector? x)           x
    (seq? x)              (vec x)
    :else                 [x]))

(defn normalize-entry [e]
  {:name        (entry-get e "name" "name")
   :base-url    (entry-get e "baseUrl" "base-url")
   :api-key-env (entry-get e "apiKeyEnv" "api-key-env")
   :credential-name (entry-get e "credentialName" "credential-name")
   :credential-fallbacks (or (entry-get e "credentialFallbacks" "credential-fallbacks") [])
   :api         (or (entry-get e "api" "api") "openai-compatible")
   ;; Extra request headers, sent as written — e.g. anthropic-workspace-id on
   ;; an entry that fronts Anthropic itself with an org-level key.
   :headers     (entry-get e "headers" "headers")
   ;; Absent means "yes" — a gateway's whole point is that we don't know its
   ;; catalogue. entry-get-bool, not entry-get: the latter chains with `or`, so
   ;; an explicit `"discover": false` was collapsed to nil and turned back on.
   :discover    (entry-get-bool e "discover" "discover" true)
   :include     (->vec (entry-get e "include" "include"))
   :exclude     (->vec (entry-get e "exclude" "exclude"))
   :endpoint-types (->vec (entry-get e "endpointTypes" "endpoint-types"))
   :types       (->vec (entry-get e "types" "types"))
   :paid-only   (entry-get-bool e "paidOnly" "paid-only" false)
   ;; Defaults TRUE, unlike the filters above: a gateway that flags a model
   ;; unavailable is stating it will not run, and make-filter ignores the key
   ;; on gateways that never report it. Set false to see everything a gateway
   ;; lists, working or not.
   :available-only (entry-get-bool e "availableOnly" "available-only" true)
   :rescue-parsing (entry-get-bool e "rescueParsing" "rescue-parsing" false)
   ;; Model ids whose chat template pre-fills <think> when thinking is on, so
   ;; the stream carries reasoning as content up to a bare </think>.
   :think-prefill (->vec (entry-get e "thinkPrefill" "think-prefill"))
   ;; New API routing mode, sent as provider.sort (see sort-fetch).
   :sort        (entry-get e "sort" "sort")
   ;; Reasoning dialect name (`relay` by default; `velona`), for a gateway
   ;; whose own reasoning switch is not the OpenAI one.
   :reasoning   (entry-get e "reasoning" "reasoning")
   ;; Absolute URL of a richer catalog than <baseUrl>/models. See
   ;; model-fetch/fetch-models — the key is sent only if it is same-origin.
   :catalog-url (entry-get e "catalogUrl" "catalog-url")
   ;; New API billing group the token was minted in. Prices the catalogue from
   ;; the relay's public pricing sheet and narrows it to what the group serves.
   :group       (let [g (entry-get e "group" "group")]
                  (when (and (string? g) (seq g)) g))
   :overhead-tokens (let [n (entry-get e "overheadTokens" "overhead-tokens")]
                      (when (and (number? n) (pos? n)) n))
   :models      (mapv (fn [m]
                        {:id             (entry-get m "id" "id")
                         :name           (entry-get m "name" "name")
                         :context-window (or (entry-get m "contextWindow" "context-window")
                                             (entry-get m "ctx" "ctx"))
                         :cost           (entry-get m "cost" "cost")})
                      (->vec (entry-get e "models" "models")))})

(defn load-settings-entries [settings]
  (let [raw (when settings (get settings "providers"))]
    (mapv normalize-entry (->vec raw))))

(defn merge-entries
  "User entries override presets of the same name."
  [presets user-entries]
  (let [named (set (keep :name user-entries))]
    (vec (concat (remove (fn [p] (contains? named (:name p))) presets)
                 user-entries))))

;; ── Credentials ──────────────────────────────────────────────

(defn credential-name
  "Which `/login` entry this provider's key is stored under.

   Two providers can front the same gateway on different protocols (yunwu and
   yunwu-claude), and they share one account. Without this, `/login yunwu` would
   authenticate only half of it."
  [entry]
  (or (:credential-name entry) (:name entry)))

(defn resolve-key
  "Env var, then a key saved by `/login <credential-name>`. Nil when neither
   exists — callers must fail loudly rather than send a placeholder."
  [entry]
  (let [env-var (:api-key-env entry)
        cred    (credential-name entry)]
    (or (when (seq (str env-var)) (aget js/process.env (str env-var)))
        (credentials/read-credential cred)
        ;; Fall back to the provider's own name when it differs, so a key saved
        ;; against either name works.
        (when (not= cred (:name entry))
          (credentials/read-credential (:name entry)))
        ;; ...and to any name this provider used to have. yunwu became openlux
        ;; in Aug 2026; a key saved by the old `/login yunwu` should keep
        ;; working rather than failing as "no credentials".
        (some (fn [n] (credentials/read-credential (str n)))
              (or (:credential-fallbacks entry) [])))))

(defn missing-key-message [entry]
  (str "No credentials for '" (:name entry) "'. "
       (if (seq (str (:api-key-env entry)))
         (str "Set the " (:api-key-env entry) " env var or run /login "
              (credential-name entry) ".")
         (str "Run /login " (credential-name entry) " to save a key."))))

;; ── Model creation ───────────────────────────────────────────

(defn pick-protocol
  "Which wire protocol to speak for one model.

   A gateway does not serve every model over every endpoint. On yunwu the
   GPT-5.x line splits: some ids are `[openai, openai-response]`, but many
   flagships — gpt-5.4, gpt-5-pro, gpt-5-codex, gpt-5.1-codex-max — are
   `[openai-response]` ONLY and 404 on /v1/chat/completions. Dispatching per
   model (the pattern custom_provider_opencode_zen already uses) is the
   difference between those models working and not being usable at all.

   `endpoints` is the model's declared supported_endpoint_types, or nil for a
   gateway that doesn't report them — in which case the entry's own `api` wins."
  [entry endpoints]
  (let [eps (set (map str (or endpoints [])))]
    (cond
      (= "anthropic" (:api entry))         :anthropic
      (= "openai-responses" (:api entry))  :responses
      ;; Only reachable over /responses.
      (and (seq eps)
           (contains? eps "openai-response")
           (not (contains? eps "openai")))  :responses
      :else                                 :chat)))

(def level-fn-atom (atom nil))

;; The active tool set lives on the agent and is only reachable once the
;; extension is activated, so the provider closes over a thunk, same as the
;; thinking level above.
(def active-tools-atom (atom (fn [] #{})))

;; ── Reasoning dialect ─────────────────────────────────────────────
;; Measured against yunwu:
;;   deepseek-v4-pro, no param         → 0 reasoning chars, and answers
;;                                       "17*23" as 403 (wrong)
;;   deepseek-v4-pro, reasoning_effort → 73-90 reasoning chars, answers 391
;;                                       (right)
;;   deepseek-v4-flash                 → already reasons by default; the param
;;                                       is accepted and changes little
;; The relay speaks the OpenAI dialect, which tops out at `high`.
;;
;; One dialect name for every preset: they are all New-API style gateways
;; speaking the same chat protocol, so the preset id is not the dispatch key.
(def ^:private reasoning-dialect "relay")

;;
;; Gateways relay vendors' models under the vendors' ids, and two families
;; speak their own dialect through them (measured 2026-11-15, z.ai direct and
;; openlux): GLM and DeepSeek V4 take `thinking` + low/high/max effort, where
;; an OpenAI `high` asks GLM for LESS than its default max. Kimi on openlux
;; reasons on any `reasoning_effort` and ignores `thinking`, so it stays here.
(defmethod rr/reasoning-body reasoning-dialect [_ level model-id]
  (or (rr/glm-deepseek-body level model-id)
      (when-let [l (rr/active-level level)]
        {:reasoning_effort (rr/openai-effort l)})))

;; Velona (measured 2026-11-15, deepseek-v4-pro and kimi-k2.6): reasoning is
;; always on and never returned; neither `reasoning_effort` nor
;; `reasoning.effort` moves output tokens, and only OpenRouter's
;; `reasoning.enabled: false` turns it off (149 → 4 tokens). So `off` is the
;; one level that can mean anything there.
(defmethod rr/reasoning-body "velona" [_ level _model-id]
  (when-not (rr/active-level level)
    {:reasoning {:enabled false}}))

(defn chat-request-rewriter
  "Lift <think> back into reasoning_content (as before), then add the relay's
   reasoning effort.

   Measured on yunwu: `deepseek-v4-pro` returns NO reasoning by default and got
   17*23 wrong (403); with `reasoning_effort` it reasons and answers 391. The
   level is read per request, since /thinking can change at any time.

   Only the OpenAI-compatible chat path uses this — the Anthropic path already
   gets thinking through `agent.thinking`, which recognises its provider tag."
  ([] (chat-request-rewriter nil))
  ([dialect]
   (fn [body-str init]
     (let [lifted (rs/lift-think-request-rewriter body-str init)]
       (try
         (let [model (some-> (js/JSON.parse lifted) .-model)]
           (rr/splice-absent lifted (rr/reasoning-body (or dialect reasoning-dialect)
                                                       (when-let [f @level-fn-atom] (f))
                                                       model)))
         (catch :default _ lifted))))))

(defn filtered-out-warning
  "A line explaining why `model-id` is not in this provider's catalog, or nil.

   The catalog filter only shapes the model LIST. `--model velona/<id>` goes
   straight to create-model, so an id deliberately kept out of the picker still
   runs — and the two reasons it gets kept out both fail quietly: Velona's free
   tier answers /v1 with an opaque `model_not_supported`, and
   qwen/qwen3.6-35b-a3b returns finish_reason=stop with no tool_calls and no
   content, which renders as thinking followed by an empty reply.

   The request is still honoured — a filtered id may be perfectly good for
   non-agent use, and second-guessing an explicit --model is not this layer's
   job. It just stops being a mystery."
  [entry model-id]
  (let [pred (model-fetch/make-filter entry)
        ;; The filter reads :type and :cost, which a bare id does not carry, so
        ;; this only catches the id-level rules — :include and :exclude. That is
        ;; the deliberate case; the free-tier one surfaces as an API error with
        ;; a message of its own.
        id    (str model-id)]
    (when-not (pred {:id id})
      (str id " is excluded from the " (:name entry) " catalog and may not work "
           "as an agent model — expect turns that think and then answer nothing. "
           "Run `/model` for the ids this provider actually lists."))))

(defn sort-fetch
  "`f` (default the global fetch, read per call) with the entry's `sort` added
   to each JSON request body as `provider.sort`, unless the body has its own
   `provider`. openlux (New API) routes on it across the token's groups:
   `price`, `speed`, `success_rate`, `auto` — measured 2026-11-16, `price`
   moved qwen3.8-max from Alibaba-2 to Self-Deployed-1, ~8x cheaper. The
   same works as a `:price` model-id suffix, which would break nyma's
   per-id window and price lookups. nil when the entry sets no sort."
  [entry & [f]]
  (when-let [sort (some-> (:sort entry) str not-empty)]
    (fn [url init]
      (let [body (some-> init .-body)
            init (if (string? body)
                   (doto (js/Object.assign #js {} init)
                     (aset "body" (try (rr/splice-absent body {:provider {:sort sort}})
                                       (catch :default _ body))))
                   init)]
        ((or f js/fetch) url init)))))

(defn create-model-fn
  "`endpoints-of` maps a model id to its declared endpoint types. It's a
   function rather than a value because discovery re-registers the provider,
   and models created later must see the refreshed list."
  [entry endpoints-of]
  (fn [model-id]
    (let [key (resolve-key entry)]
      (when-not key
        (throw (js/Error. (missing-key-message entry))))
      (when-let [w (filtered-out-warning entry model-id)]
        (d/warn "relay-provider" w))
      (case (pick-protocol entry (when endpoints-of (endpoints-of model-id)))
        ;; Native Messages API. This is the only path on which prompt caching
        ;; works: cache_control breakpoints survive it, and are dropped by the
        ;; OpenAI-compatible one.
        :anthropic
        ((createAnthropic (cond-> #js {:apiKey  key
                                       :baseURL (:base-url entry)}
                            (:headers entry) (doto (aset "headers" (clj->js (:headers entry))))
                            (:sort entry) (doto (aset "fetch" (sort-fetch entry)))))
         model-id)

        ;; /responses has native reasoning handling, so no think-lifting shim.
        :responses
        (.responses (createOpenAI (cond-> #js {:apiKey  key
                                               :baseURL (:base-url entry)}
                                    (:headers entry) (doto (aset "headers" (clj->js (:headers entry))))
                                    (:sort entry) (doto (aset "fetch" (sort-fetch entry)))))
                    model-id)

        ;; Gateways relay DeepSeek/GLM/Qwen, which stream reasoning through
        ;; `reasoning_content` and need it replayed on later turns.
        (.chat (createOpenAI #js {:apiKey        key
                                  :baseURL       (:base-url entry)
                                  :headers       (some-> (:headers entry) clj->js)
                                 
                                  ;; Gateways relay models that sometimes emit a
                                  ;; tool call as PROSE instead of tool_calls —
                                  ;; observed on velona/nemotron, which called
                                  ;; tools natively for a turn and then printed
                                  ;; <function=read>…</function> as text, so the
                                  ;; turn read as an answer and nothing ran.
                                  ;; Same failure `local` has carried a rescue
                                  ;; for; this is that rescue, opt-in per entry.
                                  :fetch (let [f (rs/make-fetch
                                                  (chat-request-rewriter (:reasoning entry))
                                                  {:think-prefill?
                                                   (when (some #(= (str %) (str model-id)) (:think-prefill entry))
                                                     ;; Only while a level is sent: thinking
                                                     ;; off, these answer as plain content.
                                                     #(some? (rr/active-level (when-let [f @level-fn-atom] (f)))))})]
                                           (let [f (if (:rescue-parsing entry)
                                                     (rescue/wrap-fetch-with-rescue f @active-tools-atom)
                                                     f)]
                                             (or (sort-fetch entry f) f)))})
               model-id)))))

(defn- ->js-model [m]
  (let [o #js {:id (str (:id m)) :name (str (or (:name m) (:id m)))}]
    (when (:context-window m) (aset o "contextWindow" (:context-window m)))
    (when-let [c (:cost m)]
      (let [cost #js {:input  (or (get c "input") (:input c) 0)
                      :output (or (get c "output") (:output c) 0)}
            ;; key-get, not `or`: a declared 0 (free cache reads) must survive.
            cr   (data/key-get c "cache-read" "cacheRead")
            cw   (data/key-get c "cache-write" "cacheWrite")]
        (when (number? cr) (aset cost "cacheRead" cr))
        (when (number? cw) (aset cost "cacheWrite" cw))
        (aset o "cost" cost)))
    o))

(defn register!
  "Register (or re-register) `entry` with `models`. Re-registering is how a
   background refresh reaches the UI: the registry's register is a plain assoc
   and the catalogue reads :models at call time, so /model updates live.

   `endpoints-box` is shared across re-registrations so a model resolved after a
   refresh dispatches on the freshly discovered endpoint types."
  [api entry models endpoints-box]
  (when endpoints-box
    (reset! endpoints-box
            (into {} (keep (fn [m]
                             (when (:endpoints m)
                               [(str (:id m)) (:endpoints m)]))
                           models))))
  (.registerProvider api (:name entry)
                     #js {:createModel (create-model-fn
                                        entry
                                        (fn [id] (get (when endpoints-box @endpoints-box)
                                                      (str id))))
                          ;; Tokens this gateway adds to every request that nyma
                          ;; never sees, so context accounting can allow for them.
                          :overheadTokens (or (:overhead-tokens entry) 0)
                          :baseUrl     (:base-url entry)
                          :apiKeyEnv   (or (:api-key-env entry) "")
                          :api         (:api entry)
                          ;; This is a gateway: its rates are its own, and its
                          ;; ids collide with the vendors it relays.
                          :unpriced    true
                          :models      (clj->js (mapv ->js-model models))}))

;; ── Entry point ──────────────────────────────────────────────

(defn cache-key
  "Model-cache name for an entry: the provider name, suffixed with the billing
   group when there is one, so changing or dropping `group` is a cache miss
   rather than 24 hours of the wrong list."
  [entry]
  (if-let [g (:group entry)]
    (str (:name entry) "@" g)
    (:name entry)))

(defn- declared-by-id [entry]
  (into {} (map (fn [m] [(str (:id m)) m]) (:models entry))))

(defn merge-declared
  "Fill the gaps discovery left, using what the settings entry declared for that
   id. DISCOVERY WINS where it has a value.

   That direction matters now that a catalog can carry real windows and prices
   (model-fetch/parse-models): the other way round, the handful of ids anyone
   bothers to declare — which are exactly the ids they use most — would be
   pinned to a hand-typed number forever, and a stale one could never
   self-heal.

   The case this was originally written for still works, because it turns on
   ABSENCE rather than precedence: a relay whose /v1/models says nothing about
   size produces no :context-window key at all, so the declared one survives."
  [discovered declared]
  (mapv (fn [m] (merge (dissoc (get declared (str (:id m))) :name) m)) discovered))

(def discovery-disabled? model-fetch/discovery-disabled?)

(defn ^:async discover!
  "Register the cached list immediately, then refresh in the background when
   stale. Never blocks startup and never throws.

   `alive?` guards the late re-registration: a refresh in flight when the
   extension is deactivated would otherwise resurrect a provider that
   unregisterProvider has already removed."
  [api entry alive? endpoints-box]
  (let [pred     (model-fetch/make-filter entry)
        declared (declared-by-id entry)
        ;; The group is part of the cache identity: its prices and its
        ;; narrowing are applied at refresh, so a list cached under another
        ;; group (or none) is the wrong list, however fresh.
        ckey     (cache-key entry)
        cached   (model-fetch/cached-models ckey pred)]
    (when (and (alive?) (seq (:models cached)))
      (register! api entry (merge-declared (:models cached) declared) endpoints-box))
    (when (and (not (:fresh? cached)) (not (discovery-disabled?)))
      (when-let [key (resolve-key entry)]
        ;; A billing group prices the catalogue and narrows it to what the
        ;; group serves. The sheet is public and fetched without the key. When
        ;; it is unavailable or does not know the group, discovery proceeds as
        ;; for any relay: unfiltered, unpriced — never nothing.
        (let [costs (when-let [g (:group entry)]
                      (let [sheet (js-await (model-fetch/fetch-pricing (:base-url entry)))
                            c     (when sheet (model-fetch/group-costs sheet g))]
                        (cond
                          (nil? sheet)
                          (d/warn "relay-provider"
                                  (str (:name entry) ": pricing sheet unavailable at "
                                       (model-fetch/pricing-url (:base-url entry))
                                       " — listing the whole catalogue, unpriced"))
                          (empty? c)
                          (d/warn "relay-provider"
                                  (str (:name entry) ": pricing sheet has no billing group " g
                                       " — listing the whole catalogue, unpriced")))
                        (when (seq c) c)))
              pred* (if costs
                      (fn [m] (and (pred m) (contains? costs (str (:id m)))))
                      pred)
              price (when costs
                      (fn [m] (if-let [c (get costs (str (:id m)))] (assoc m :cost c) m)))]
          (when-let [fresh (js-await (model-fetch/refresh!
                                      ckey (:base-url entry) key pred*
                                      (:catalog-url entry) price))]
            (when (alive?)
              (register! api entry (merge-declared fresh declared) endpoints-box))))))))

(defn ^:export default [api]
  (reset! level-fn-atom (rr/level-reader (when (.-getThinkingLevel api) #(.getThinkingLevel api))))
  (reset! active-tools-atom (rescue/active-tools-fn api))
  (let [settings   (.settings api)
        user       (try (load-settings-entries settings)
                        (catch :default e
                          (d/warn "relay-provider" (str "bad `providers` setting: " (.-message e)))
                          []))
        entries    (merge-entries presets user)
        registered (atom [])
        disposed?  (atom false)
        alive?     (fn [] (not @disposed?))]

    (doseq [entry entries]
      (when (and (seq (str (:name entry))) (seq (str (:base-url entry))))
        (try
          ;; Register the seed list synchronously so the provider resolves even
          ;; if discovery never completes.
          (let [endpoints-box (atom {})]
            (register! api entry (:models entry) endpoints-box)
            (swap! registered conj (:name entry))
            (when (:discover entry)
              (-> (discover! api entry alive? endpoints-box)
                  (.catch (fn [e]
                            (d/warn "relay-provider" (str "discovery failed for " (:name entry) ": " (.-message e))))))))
          (catch :default e
            (d/warn "relay-provider" (str "failed to register " (:name entry) ": " (.-message e)))))))

    (fn []
      (reset! disposed? true)
      (doseq [name @registered]
        (try (.unregisterProvider api name)
             (catch :default _ nil))))))
