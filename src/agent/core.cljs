(ns agent.core
  "Agent state, `create-agent` factory."
  (:require ["ai" :refer [streamText generateText]]
            [agent.events :refer [create-event-bus]]
            [agent.tools :refer [builtin-tools]]
            [agent.tool-registry :refer [create-registry]]
            [agent.middleware :refer [create-pipeline]]
            [agent.state :refer [create-agent-store]]
            [agent.providers.registry :refer [create-provider-registry]]
            [agent.providers.builtins :refer [builtin-providers-for]]
            [agent.model-info :refer [create-model-registry]]
            [agent.tool-metadata :as tool-metadata]
            [agent.keybinding-registry :as kbr]
            [agent.thinking :as thinking-util]
            [agent.pricing :as pricing]
            [agent.debug :as d]))

(defn- filter-tools-by-policy
  "Filter a tools map using capability/mode constraints.
   All three opts are optional — nil means no restriction on that axis.

   :require-capabilities — tool MUST declare ALL of these capability keywords
   :exclude-capabilities — tool MUST NOT declare ANY of these capability keywords
   :modes                — tool MUST be allowed in at least one of these modes
                           (tools with nil :modes pass every mode check)"
  [tools {:keys [require-capabilities exclude-capabilities modes]}]
  (if (and (nil? require-capabilities) (nil? exclude-capabilities) (nil? modes))
    tools  ;; fast path — no filters, preserve original map
    (into {}
          (filter (fn [[tool-name _]]
                    (and
                     ;; Must have every required capability
                     (or (nil? require-capabilities)
                         (every? #(tool-metadata/has-capability? tool-name %) require-capabilities))
                     ;; Must not have any excluded capability
                     (or (nil? exclude-capabilities)
                         (not (some #(tool-metadata/has-capability? tool-name %) exclude-capabilities)))
                     ;; Must be allowed in at least one of the requested modes
                     (or (nil? modes)
                         (some #(tool-metadata/allowed-in-mode? tool-name %) modes))))
                  tools))))

(defn create-agent
  "Create an agent instance. Config is a plain JS object with:
   :model, :system-prompt, :tools, :max-steps, :extensions, :settings

   Optional gateway/mode keys (all default nil = no filtering):
   :require-capabilities — #{kw} tool must declare ALL of these capabilities
   :exclude-capabilities — #{kw} tool must NOT declare ANY of these capabilities
   :modes                — #{kw} tool must be allowed in at least one of these modes"
  [{:keys [model system-prompt tools max-steps max-extensions extensions settings
           require-capabilities exclude-capabilities modes thinking]
    :or   {max-steps 20 max-extensions 0}}]
  (let [tool-filter-opts  {:require-capabilities require-capabilities
                           :exclude-capabilities exclude-capabilities
                           :modes                modes}
        events            (create-event-bus)
        ;; :tools must be a map of {name → tool-object} or nil.
        ;; Vectors/arrays are silently ignored to prevent merge corruption.
        extra-tools       (if (and tools (map? tools)) tools {})
        ;; Apply capability/mode filters before building the registry.
        ;; When all filter opts are nil this is a no-op (fast path).
        filtered-builtins (filter-tools-by-policy builtin-tools tool-filter-opts)
        filtered-extras   (filter-tools-by-policy extra-tools tool-filter-opts)
        tool-registry     (create-registry (merge filtered-builtins filtered-extras))
        ;; agent-ref is an atom set after agent creation so the pipeline
        ;; can lazily create extension contexts during tool execution.
        agent-ref         (atom nil)
        middleware        (create-pipeline events nil agent-ref settings)
        steer-queue       (atom [])
        follow-queue      (atom [])
        retry-state       (atom nil)   ;; nil | {:reason str :inject [msg]}
        commands          (atom {})
        shortcuts         (atom {})
        ;; Keybinding registry — action-id → combo, built from defaults
        ;; + optional user overrides (applied later by cli.cljs).
        keybinding-registry (atom (kbr/create-registry))
        ;; cli.cljs passes the settings MANAGER here, not a settings map — it
        ;; is a record of :get/:set-override/:apply-overrides. Reading a config
        ;; key straight off it always returned nil, so every value below
        ;; silently fell back to its default and nothing a user configured
        ;; applied. Tests pass a plain map, so accept both.
        merged-settings   (if (and settings (fn? (:get settings)))
                            ((:get settings))
                            (or settings {}))
        ;; Autocomplete provider registry — fresh per agent.
        provider-registry (create-provider-registry (builtin-providers-for merged-settings))
        ;; Seeded from --thinking / settings :thinking, both of which used to be
        ;; parsed and dropped. "off" sends no reasoning parameter at all.
        thinking-level    (atom (let [t (str (or thinking "off"))]
                                  (if (thinking-util/valid-level? t) t "off")))
        abort-controller  (atom (js/AbortController.))
        inter-events      (create-event-bus)  ;; Inter-extension communication bus
        flags             (atom {})           ;; Extension CLI flags {name → {:description :type :default :value}}
        model-registry    (create-model-registry)
        state             (atom {:messages           []
                                 :model              model
                                 :active-tools       (set (keys filtered-builtins))
                                 :total-input-tokens  0
                                 :total-output-tokens 0
                                 :total-cost          0.0
                                 :turn-count          0
                                 :active-executions   #{}
                                 :active-skills       #{}
                                 ;; Two orthogonal axes: :active-role = MODEL role
                                 ;; (drives the model); :permission-mode = permission
                                 ;; mode (drives the approval policy + plan gate).
                                 :active-role         :default
                                 :permission-mode     "default"})
        ;; Event-sourced store shares the same atom as :state
        store             (create-agent-store @state state)
        _                 (when-let [bad (seq (pricing/apply-user-prices! (get merged-settings :pricing)))]
                            (d/warn "settings" (str "pricing: ignored " (.join (clj->js bad) ", ")
                                                    " — each must be [input output] or [input output cache-read cache-write], USD per 1M")))]
    (let [agent {:events            events
                 :config            {:model                model
                                     :system-prompt        system-prompt
                                     :max-steps            max-steps
                                     ;; 0 unless the CLI says otherwise: a subagent's
                                     ;; step budget is sized by its parent.
                                     :max-extensions       max-extensions
                                     ;; The loop hardcoded maxRetries 5 while
                                     ;; claiming to match this setting, so a
                                     ;; user asking for 3 silently got 6
                                     ;; attempts. Carry it through instead.
                                     ;; Same carry as :max-retries — the loop
                                     ;; must not hardcode what settings owns.
                                     :max-output-tokens    (let [n (get merged-settings :max-output-tokens)]
                                                             (when (number? n) n))
                                     :temperature          (let [t (get merged-settings :temperature)]
                                                             (if (number? t) t 0.2))
                                     ;; After a step cap, one tool-less call so
                                     ;; the run ends with a report, not silence.
                                     :step-cap-report      (let [v (get merged-settings :step-cap-report)]
                                                             (if (some? v) (boolean v) true))
                                     ;; An empty turn (no text, no tool call)
                                     ;; gets one continue-nudge.
                                     :empty-turn-nudge     (let [v (get merged-settings :empty-turn-nudge)]
                                                             (if (some? v) (boolean v) true))
                                     :max-retries          (let [r (get merged-settings :retry)
                                                                 on? (let [e (get r :enabled)]
                                                                       (if (some? e) (boolean e) true))
                                                                 n   (get r :max-retries)]
                                                             (if on? (or n 5) 0))
                                     :require-capabilities require-capabilities
                                     :exclude-capabilities exclude-capabilities
                                     :modes                modes}
                 :tool-registry     tool-registry
                 :middleware        middleware
                 :steer-queue       steer-queue
                 :follow-queue      follow-queue
                 :retry-state       retry-state
                 :commands          commands
                 :shortcuts         shortcuts
                 :keybinding-registry keybinding-registry
                 :state             state
                 :store             store
                 :extensions        extensions
                 :provider-registry provider-registry
                 :thinking-level    thinking-level
                 :abort-controller  abort-controller
                 :inter-events      inter-events
                 :flags             flags
                 :model-registry    model-registry
                 ;; Settings manager (injected by cli.cljs)
                 :settings          settings
                 ;; Session is attached later by cli.cljs
                 :session           (atom nil)}]
      ;; Set agent-ref so the middleware pipeline can create extension contexts
      (reset! agent-ref agent)
      agent)))
