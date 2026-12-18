(ns agent.extensions
  "Extension API factory."
  (:require [agent.utils.data :as data]
            [agent.loop :refer [steer follow-up]]
            [agent.sessions.compaction :as compaction]
            [agent.extension-context :refer [create-extension-context]]
            [agent.token-estimation :as te]
            [agent.providers.registry :as registry-utils :refer [build-provider-entry]]
            [agent.model-info :as model-info]
            [agent.tool-metadata :as tool-metadata]
            [agent.pricing :as pricing]
            [agent.ui.status-line-segments :as status-segments]
            [agent.utils.js-interop :as ji]
            [agent.debug :as dbg]))

(defn ext-flag-short-name
  "The CLI-visible name for a registered flag. Registration is namespace-scoped
   as `ns__name` (extension_scope uses `__`, not `/`, to satisfy the Anthropic
   tool-name pattern), so the short name has to survive BOTH separators —
   splitting on `/` alone made every extension flag unreachable from the CLI."
  [full-name]
  (last (.split (last (.split (str full-name) "/")) "__")))

(defn parse-ext-flag-argv
  "Parse `--ext-name` / `--ext-name=value` out of argv into
   {short-name raw-value-or-nil}. nil value means the bare boolean form.
   Pure over the argv you pass; defaults to this process's argv."
  ([] (parse-ext-flag-argv (.slice js/process.argv 2)))
  ([argv]
   (reduce (fn [acc arg]
             (if-not (.startsWith (str arg) "--ext-")
               acc
               (let [rest-arg (.slice (str arg) 6)
                     eq-idx   (.indexOf rest-arg "=")]
                 (if (>= eq-idx 0)
                   (assoc acc (.slice rest-arg 0 eq-idx) (.slice rest-arg (inc eq-idx)))
                   (assoc acc rest-arg nil)))))
           {}
           argv)))

(defn coerce-flag-default
  "Coerce a registered flag's `:default` to its declared type.

   `coerce-flag-value` only ever saw CLI argv, where absence is `:absent` and a
   bare flag is nil. A default arrives already-typed from a literal, or
   wrongly-typed from settings JSON. nil means \"no default\" and must stay nil,
   so this cannot reuse coerce-flag-value's nil-means-true boolean rule. Pure."
  [type raw]
  (cond
    (nil? raw)         nil
    (= type "boolean") (cond (boolean? raw) raw
                             (= raw "false") false
                             (= raw "true")  true
                             :else           (boolean raw))
    (= type "number")  (if (number? raw) raw (js/Number raw))
    (= type "string")  (str raw)
    :else              raw))

(defn coerce-flag-value
  "Coerce a raw CLI string to the flag's declared type. `raw` is :absent when
   the flag was not passed (→ nil, so the default applies), or nil for the bare
   boolean form."
  [type raw]
  (cond
    (= raw :absent) nil
    (= type "boolean") (if (nil? raw) true (not= raw "false"))
    (= type "number")  (js/Number raw)
    (= type "string")  (or raw "")
    :else raw))

;; Collect events whose answer IS the permission decision. An extension may
;; subscribe to them (that is how model_roles applies a policy); it may not
;; emit them, or it could grant itself anything by asking and answering.
(def gate-only-events #{"permission_request" "tool_access_check"})

(defn create-extension-api
  "Build the API object that extensions receive.
   Covers pi-mono's ExtensionAPI surface:
   - Event subscription (on/off)
   - Tool management (registerTool, unregisterTool, getActiveTools, getAllTools, setActiveTools)
   - Command registration (registerCommand, unregisterCommand, getCommands)
   - Shortcut registration (registerShortcut, unregisterShortcut)
   - Messaging (sendMessage, sendUserMessage)
   - Middleware (addMiddleware, removeMiddleware)
   - Shell execution (exec)
   - Session entries (appendEntry, setSessionName, getSessionName)
   - Provider management (registerProvider, unregisterProvider)
   - Model/thinking control (setModel, getThinkingLevel, setThinkingLevel)
   - Inter-extension events
   - UI hooks"
  [agent]
  (let [;; event → Map(handler → wrapped). A JS Map keyed by identity: squint's
        ;; `assoc` stringifies a function key, so two closures with the same
        ;; source collapsed into one entry and `off` removed the wrong one.
        ;; Nested per event so one handler on two events keeps both wrappers.
        handler-map   (js/Map.)
        watch-counter (atom 0)
        ;; provider name → pricing keys it wrote, so unregister can undo them.
        provider-rows (atom {})]
    #js {:on                (fn [event handler & [priority]]
                              (let [wrapped (fn [data]
                                              (handler data (create-extension-context agent)))
                                    m       (or (.get handler-map event)
                                                (let [nm (js/Map.)] (.set handler-map event nm) nm))]
                                (.set m handler wrapped)
                                ((:on (:events agent)) event wrapped priority)))
         :off               (fn [event handler]
                              (let [m       (.get handler-map event)
                                    wrapped (or (and m (.get m handler)) handler)]
                                (when m (.delete m handler))
                                ((:off (:events agent)) event wrapped)))

       ;; ── Tool management ─────────────────────────────────
         :registerTool      (fn [name tool-def]
                              ;; Optional `:safety` on the def feeds the
                              ;; permission gate's category and file-editing?
                              ;; e.g. #js {:destructive? true
                              ;;           :capabilities ["filesystem" "write"]}
                              (when-let [s (and tool-def (aget tool-def "safety"))]
                                (let [caps (aget s "capabilities")
                                      cat  (aget s "category")]
                                  (tool-metadata/register-metadata!
                                   name
                                   (cond-> {:destructive?           (boolean (aget s "destructive?"))
                                            :network?               (boolean (aget s "network?"))
                                            :read-only?             (boolean (aget s "read-only?"))
                                            :requires-confirmation? (boolean (aget s "requires-confirmation?"))
                                            :long-running?          (boolean (aget s "long-running?"))}
                                     caps (assoc :capabilities (set caps))
                                     cat  (assoc :category (keyword cat))))))
                              ((:register (:tool-registry agent)) name tool-def))
         :unregisterTool    (fn [name]
                              (tool-metadata/unregister-metadata! name)
                              ((:unregister (:tool-registry agent)) name))
         :getActiveTools    (fn [] (clj->js (keys ((:get-active (:tool-registry agent))))))
         :getAllTools        (fn [] (clj->js (keys ((:all (:tool-registry agent))))))
         :getTool           (fn [name] (get ((:all (:tool-registry agent))) name))
         ;; Run a registered tool through the middleware pipeline under its
         ;; OWN name — hooks, permission gate, tracking all apply, unlike a
         ;; direct `.execute`. For tools that call tools (code mode). Resolves
         ;; #js {:ok bool :result any :error str :denied bool}; never rejects.
         ;; The parent's whole gate for a call that runs elsewhere (a subagent).
         ;; `source` labels the prompt. Resolves #js {:allowed bool :reason str}.
         :checkPermission   (fn [tool args source original-args]
                              (if-let [pipeline (:middleware agent)]
                                (-> ((:check-permission pipeline) tool args source original-args)
                                    (.then (fn [ctx]
                                             #js {:allowed (not (:cancelled ctx))
                                                  :reason  (:cancel-reason ctx)})))
                                (js/Promise.resolve #js {:allowed false :reason "No middleware pipeline"})))
         ;; The parent's before_tool_call and tool_call hooks for that same
         ;; call. Resolves what a handler of those would return.
         :runToolHooks      (fn [tool args exec-id]
                              (-> ((:check-hooks (:middleware agent)) tool args exec-id)
                                  (.then (fn [ctx]
                                           (cond
                                             (:cancelled ctx) #js {:block true :reason (:cancel-reason ctx)}
                                             (:skip? ctx)     #js {:skip true :result (:result ctx)}
                                             (:original-args ctx) #js {:args (:args ctx)}
                                             :else nil)))))
         :executeTool       (fn [name args & [opts]]
                              (let [t        (get ((:all (:tool-registry agent))) name)
                                    pipeline (:middleware agent)]
                                (cond
                                  (nil? t)        (js/Promise.resolve #js {:ok false :error (str "Unknown tool: " name)})
                                  (nil? pipeline) (js/Promise.resolve #js {:ok false :error "No middleware pipeline"})
                                  :else
                                  (-> ((:execute pipeline) name t (or args #js {})
                                                           {:preapproved (set (or (some-> opts .-preapproved) []))
                                                            :signal      (some-> opts .-signal)
                                                            :nested?     true})
                                      (.then (fn [ctx]
                                               (cond
                                                 (:cancelled ctx)
                                                 #js {:ok false :denied true
                                                      :error (or (:cancel-reason ctx) "Permission denied")}
                                                 (and (:error ctx) (nil? (:result ctx)))
                                                 #js {:ok false :error (or (some-> (:error ctx) .-message) (str (:error ctx)))}
                                                 :else
                                                 ;; Text as hooks left it but before the model-facing
                                                 ;; cut: a script filters it itself, and a
                                                 ;; tool_result/tool_complete rewrite must still
                                                 ;; apply. Structured results keep :result.
                                                 ;; Data a tool attached in `details` (MCP
                                                 ;; structuredContent, saved files) unless a
                                                 ;; hook rewrote the text — then the rewrite.
                                                 (let [raw     (:raw-result ctx)
                                                       hooked  (:hooked-result ctx)
                                                       orig    (if (string? raw) raw (some-> raw .-summary))
                                                       d       (:result-details ctx)
                                                       data    (when (and d (or (nil? hooked) (= hooked orig)))
                                                                 (cond (some? (.-structured d)) (.-structured d)
                                                                       (.-files d) #js {:text orig :files (.-files d)}))]
                                                   #js {:ok      (not (:result-is-error ctx))
                                                        :result  (cond (some? data)  data
                                                                       (string? raw) (or hooked raw)
                                                                       :else         (:result ctx))
                                                        :error   (when (:result-is-error ctx) (str (:result ctx)))}))))
                                      (.catch (fn [e] #js {:ok false :error (str (or (.-message e) e))}))))))
         :setActiveTools    (fn [names]
                              ((:set-active (:tool-registry agent)) (set (or names []))))

       ;; ── Command registration ────────────────────────────
         :registerCommand   (fn [name opts]
                              (swap! (:commands agent) assoc name opts))
         :unregisterCommand (fn [name]
                              (swap! (:commands agent) dissoc name))
         :getCommands       (fn [] @(:commands agent))

       ;; ── Shortcut registration ───────────────────────────
         ;; 2-arg form stores the BARE FN, exactly as before — the shape
         ;; keybindings/shortcut-handler and every existing caller expect.
         ;; An opts map (`{description: "Search prompt history"}`) is what
         ;; /hotkeys prints, so a shortcut can say what it does instead of
         ;; being listed as a key with no explanation.
         :registerShortcut  (fn [key handler opts]
                              (let [desc (when opts
                                           (or (aget opts "description")
                                               (aget opts "desc")))]
                                (swap! (:shortcuts agent) assoc key
                                       (if (seq (str (or desc "")))
                                         {:handler handler :description (str desc)}
                                         handler))))
         :unregisterShortcut (fn [key]
                               (swap! (:shortcuts agent) dissoc key))

       ;; ── Messaging ───────────────────────────────────────
         :sendMessage       (fn [msg]
                              ;; Deliberately NOT through the store. Its
                              ;; subscribers include the session persister,
                              ;; and a hook-injected message (SessionStart
                              ;; additionalContext) is re-injected on every
                              ;; resume — persisting it stacks one copy per
                              ;; resume and abandons the crash checkpoint.
                              ;; This is ephemeral context, not transcript.
                              (swap! (:state agent) update :messages conj msg))
         :sendUserMessage   (fn [text opts]
                              (let [deliver-as (or (and opts (.-deliverAs opts)) "steer")]
                                (dbg/debug "sendUserMessage"
                                           (str "deliverAs: " deliver-as
                                                " | text: " (.slice (str text) 0 200)
                                                " | stack: " (.-stack (js/Error.))))
                                (case deliver-as
                                  "steer"    (steer agent {:role "user" :content text})
                                  ;; :synthetic: an extension wrote it, not the user, so
                                  ;; per-prompt work (skill judge, clarify) skips its run
                                  "followUp" (follow-up agent {:role "user" :content text
                                                               :turn {:synthetic true}}))))

       ;; ── State access ────────────────────────────────────
       ;; Extensions read from agent state, push events back through the
       ;; bus, and (for those that need direct mutation) reach :__state-atom.
         :getState          (fn [] @(:state agent))
         :dispatch          (fn [event-type data]
                              ((:emit (:events agent))
                               (str event-type)
                               (clj->js data)))
         ;; The store path `dispatch` never was: runs the registered reducers
         ;; (`state.cljs` core-reducers) so an extension can clear or replace
         ;; messages without reaching into `__state_atom`.
         :dispatchState     (fn [event-type data]
                              ((:dispatch! (:store agent)) (str event-type) (or data {})))
         :onStateChange     (fn [listener]
                              ;; Returns an unsubscribe fn. Keyed by a counter
                              ;; token: squint stores watches in a plain object,
                              ;; so a function key is stringified and two
                              ;; listeners with identical source shared a slot.
                              (let [k (str "ext-watch-" (swap! watch-counter inc))]
                                (add-watch (:state agent) k
                                           (fn [_k _r _o n] (listener n)))
                                (fn [] (remove-watch (:state agent) k))))
         ;; Dot accessor `.-__state-atom` compiles to `.__state_atom` in
         ;; squint (hyphens become underscores), so use the underscore
         ;; spelling here too — otherwise the JS property name and the
         ;; lookup name don't match and consumers get nil.
         :__state_atom      (:state agent)

       ;; ── Middleware API ──────────────────────────────────
         :addMiddleware     (fn [interceptor & [opts]]
                              (when-let [pipeline (:middleware agent)]
                                ((:add pipeline) interceptor opts)))
         :removeMiddleware  (fn [interceptor-name]
                              (when-let [pipeline (:middleware agent)]
                                ((:remove pipeline) interceptor-name)))

       ;; ── Shell execution ─────────────────────────────────
         ;; Async: a missing binary throws out of Bun.spawn, and pi's callers
         ;; write `pi.exec(…).catch(…)`.
         :exec              ^:async (fn [cmd args]
                                      (let [cmd-args (into [cmd] (or args []))
                                            proc     (js/Bun.spawn (clj->js cmd-args)
                                                                   #js {:cwd    (js/process.cwd)
                                                                        :stdout "pipe"
                                                                        :stderr "pipe"})]
                                        (js-await (.-exited proc))
                                        (let [results (js-await (js/Promise.all
                                                                 #js [(.text (.-stdout proc))
                                                                      (.text (.-stderr proc))]))]
                                          #js {:stdout (aget results 0)
                                               :stderr (aget results 1)})))

       ;; ── Long-lived process spawning ────────────────────
         :spawn             (fn [cmd args opts]
                              (let [cmd-args (into [cmd] (or args []))
                                    js-opts  (or opts #js {})
                                    proc     (js/Bun.spawn (clj->js cmd-args)
                                                           #js {:cwd    (or (.-cwd js-opts) (js/process.cwd))
                                                                :stdout "pipe"
                                                                :stderr "pipe"
                                                                :stdin  "pipe"
                                                                :env    (or (.-env js-opts) js/process.env)})]
                                #js {:pid    (.-pid proc)
                                     :stdin  (.-stdin proc)
                                     :stdout (.-stdout proc)
                                     :stderr (.-stderr proc)
                                     :kill   (fn [& [sig]] (.kill proc (or sig "SIGTERM")))
                                     :exited (.-exited proc)
                                     :ref    proc}))

       ;; ── Session entries (pi-compat: appendEntry) ────────
         :appendEntry       (fn [entry-type data]
                              (when-let [session @(:session agent)]
                                ((:append session)
                                 {:role     (str entry-type)
                                  :content  (if (string? data) data (js/JSON.stringify data))
                                  :metadata {:source "extension" :entry-type (str entry-type)}})))

       ;; ── Session naming/labeling ─────────────────────────
         :setSessionName    (fn [name]
                              (when-let [session @(:session agent)]
                                (when-let [f (:set-session-name session)]
                                  (f name))))
         :getSessionName    (fn []
                              (when-let [session @(:session agent)]
                                (when-let [f (:get-session-name session)]
                                  (f))))
         ;; The file this session persists to — the closest thing nyma has
         ;; to Claude Code's transcript_path, and its basename is the id
         ;; /resume lists. Hook scripts key on both.
         :getSessionFile    (fn []
                              (when-let [session @(:session agent)]
                                (when-let [f (:get-file-path session)]
                                  (f))))

         ;; The current leaf entry id, and the tree as {id, parentId, role}
         ;; rows — enough to tell which entries a branch keeps.
         :getLeafId         (fn []
                              (when-let [session @(:session agent)]
                                (when-let [f (:leaf-id session)] (f))))
         :getSessionEntries (fn []
                              (when-let [session @(:session agent)]
                                (when-let [f (:get-tree session)]
                                  (clj->js (mapv (fn [e] {:id (:id e) :parentId (:parent-id e) :role (:role e)})
                                                 (f))))))

       ;; ── Status line segments ────────────────────────────
         :registerStatusSegment
         (fn [id config]
           (status-segments/register-segment (str id)
                                             {:category     (or (.-category config) :extension)
                                              :auto-append? (boolean (.-autoAppend config))
                                              :position     (case (.-position config)
                                                              "left"  :left
                                                              "right" :right
                                                              :right)
                                              :render       (.-render config)}))
         :unregisterStatusSegment
         (fn [id]
           (status-segments/unregister-segment (str id)))

       ;; ── Provider management ─────────────────────────────
         :registerProvider  (fn [name config]
                              (let [;; Convert JS config to CLJ via JSON round-trip
                                    cfg-raw (ji/js->clj* config)
                                  ;; Extract functions that survive JSON (they won't — handle separately)
                                    create-fn (or (.-createModel config) (aget config "create-model"))
                                    oauth-obj (.-oauth config)
                                    stream-fn (.-streamFn config)
                                  ;; Build CLJ config from JSON-safe fields
                                    cfg {:create-model  create-fn
                                         :base-url      (data/conf-get cfg-raw :base-url)
                                         :api-key-env   (data/conf-get cfg-raw :api-key-env)
                                         :api           (.-api cfg-raw)
                                       ;; Tokens this provider adds to every
                                       ;; request that nyma cannot see — a
                                       ;; gateway's injected system prompt, say.
                                         :overhead-tokens (data/conf-get cfg-raw :overhead-tokens)
                                         :stream-fn     stream-fn
                                         :oauth         (when oauth-obj
                                                          {:name          (.-name oauth-obj)
                                                           :login         (.-login oauth-obj)
                                                           :refresh-token (data/conf-get oauth-obj :refresh-token)
                                                           :get-api-key   (data/conf-get oauth-obj :get-api-key)})}
                                  ;; Extract model list
                                    models-arr (.-models config)
                                    models (when models-arr
                                             (vec (map (fn [m]
                                                         {:id             (.-id m)
                                                          :name           (.-name m)
                                                          ;; No default: a fabricated context window is
                                                          ;; worse than none, because compaction plans
                                                          ;; against it. Left nil, the model registry
                                                          ;; falls through to the vendor's own entry.
                                                          :context-window (data/conf-get m :context-window)
                                                          :max-tokens     (data/conf-get m :max-tokens)
                                                          :reasoning      (.-reasoning m)
                                                          :input          (when (.-input m) (vec (.-input m)))
                                                          :cost           (when (.-cost m)
                                                                            {:input  (.-input (.-cost m))
                                                                             :output (.-output (.-cost m))
                                                                             ;; Optional: lets a provider price
                                                                             ;; cached input separately. conf-get keeps
                                                                             ;; a declared 0 (an `or` would coerce it to
                                                                             ;; nil, and a provider advertising FREE cache
                                                                             ;; reads billed them at the full input rate).
                                                                             :cache-read  (data/conf-get (.-cost m) :cache-read)
                                                                             :cache-write (data/conf-get (.-cost m) :cache-write)})})
                                                       models-arr)))
                                    cfg (if models (assoc cfg :models models) cfg)
                                  ;; Remove nil create-model so build-provider-entry can auto-generate
                                    cfg (if (:create-model cfg) cfg (dissoc cfg :create-model))
                                    entry (build-provider-entry name cfg)]
                              ;; Register provider
                                ((:register (:provider-registry agent)) name entry)
                              ;; A gateway/relay carries OTHER vendors' models under
                              ;; those vendors' own ids. Two consequences:
                              ;;   - it must not write bare-id entries, or it silently
                              ;;     overwrites the first-party provider's metadata
                              ;;     (last registration wins);
                              ;;   - its costs must not fall back to the bare id, or
                              ;;     we display a price the user isn't charged.
                                (let [gateway? (boolean (.-unpriced config))
                                      qualify  (fn [id] (str name "/" id))
                                      ;; Only rows THIS registration adds are
                                      ;; recorded for undo — a row already
                                      ;; present belongs to whoever wrote it.
                                      was-unpriced? (contains? @pricing/unpriced-providers name)
                                      price!   (fn [k rates]
                                                 (when-not (contains? @pricing/token-costs k)
                                                   (swap! provider-rows update-in [name :pricing] conj k))
                                                 (swap! pricing/token-costs assoc k rates))]
                                  (if gateway?
                                    (swap! pricing/unpriced-providers conj name)
                                    (swap! pricing/unpriced-providers disj name))
                                ;; Auto-register model metadata. Non-gateway providers
                                ;; register both keys so bare-id callers keep working;
                                ;; the qualified key disambiguates shared model ids.
                                  (when models
                                    ((:register (:model-registry agent))
                                     (into {} (mapcat (fn [m]
                                                        (let [meta {:context-window (:context-window m)
                                                                    :max-tokens     (:max-tokens m)}
                                                              q    [[(qualify (:id m)) meta]]]
                                                          (if gateway?
                                                            q
                                                            (cons [(:id m) meta] q))))
                                                      models)))
                                  ;; Auto-register pricing
                                    ;; Re-registering the same name (relay does:
                                    ;; seed list, then discovered list) must KEEP
                                    ;; the rows the first call recorded.
                                    (swap! provider-rows update name
                                           #(or % {:gateway? (and gateway? (not was-unpriced?))
                                                   :pricing  []}))
                                    (doseq [m models]
                                      (when-let [cost (:cost m)]
                                        ;; 4-element form only when a cache rate
                                        ;; is declared; otherwise keep the plain
                                        ;; [input output] shape so nothing that
                                        ;; reads these pairs has to change.
                                        (let [cr (:cache-read cost)
                                              cw (:cache-write cost)
                                              rates (if (or (number? cr) (number? cw))
                                                      [(or (:input cost) 0)
                                                       (or (:output cost) 0)
                                                       cr cw]
                                                      [(or (:input cost) 0)
                                                       (or (:output cost) 0)])]
                                          (when-not gateway?
                                            (price! (:id m) rates))
                                          (price! (qualify (:id m)) rates))))))))
         :unregisterProvider (fn [name]
                               ((:unregister (:provider-registry agent)) name)
                               ;; Undo the global pricing rows registerProvider
                               ;; wrote, or a reload re-adds them on top.
                               ;; Model-registry entries stay: re-registering
                               ;; identical metadata is idempotent.
                               (when-let [row (get @provider-rows name)]
                                 (swap! pricing/token-costs #(apply dissoc % (:pricing row)))
                                 (when (:gateway? row)
                                   (swap! pricing/unpriced-providers disj name))
                                 (swap! provider-rows dissoc name)))

       ;; ── Model control ───────────────────────────────────
         :setModel          (fn [model-spec]
                              (let [apply! (fn [model provider spec]
                                             ((:dispatch! (:store agent)) :model-changed {:model model})
                                             ;; Update config for the loop to pick up
                                             (set! (.-model (:config agent)) model)
                                             ;; The user-facing provider name, so the
                                             ;; status line renders `<provider>/<model>`
                                             ;; — the AI SDK's `model.provider` is a class
                                             ;; name like "openai.chat".
                                             (aset (:config agent) "active-provider-name" provider)
                                             ((:emit (:events agent)) "model_select"
                                                                      {:model    model
                                                                       :modelId  spec
                                                                       :provider provider}))]
                               (if (and (some? model-spec) (not (string? model-spec)))
                              ;; A model OBJECT (pi's `setModel(model)`, or what
                              ;; `resolveModel` returned) is used as is; stringifying
                              ;; it made the id "[object Object]".
                                (apply! model-spec "" (str (or (.-modelId model-spec) "")))
                              ;; First-slash split (shared with the CLI --model
                              ;; parser): HuggingFace-style ids like
                              ;; poolside/Laguna-S-2.1-NVFP4 contain slashes —
                              ;; the old split-on-every-slash kept only the org
                              ;; segment as the model id.
                              (let [registry (:provider-registry agent)
                                    [provider model-id] (registry-utils/split-model-spec model-spec)
                                    _ (when (empty? (.trim (str model-id)))
                                        (throw (js/Error. (str "No model id in '" model-spec "' (use provider/model)"))))
                                    ;; A bare id: the provider I'm using if it serves
                                    ;; it, else the one provider that declares it.
                                    provider (or provider
                                                 (registry-utils/provider-for-bare-id
                                                  ((:list registry))
                                                  (aget (:config agent) "active-provider-name")
                                                  model-id))]
                                ;; An unresolved spec used to be stored as the raw
                                ;; string, and the AI SDK routes a string model to
                                ;; Vercel's AI Gateway — the user got "AI Gateway
                                ;; authentication failed" instead of "unknown
                                ;; provider". Throwing is setModel's failure signal;
                                ;; config.model stays as it was.
                                (when-not (and provider ((:get registry) provider))
                                  (throw (js/Error.
                                          (str "Unknown provider for model '" model-spec "'"
                                               (if provider (str ": '" provider "'") " (use provider/model)")
                                               ". Known: "
                                               (.join (clj->js (sort (keys ((:list registry))))) ", ")))))
                                (apply! ((:resolve registry) provider model-id)
                                        (or provider "") (str model-spec))))))

       ;; ── Side-effect-free model resolution ───────────────
       ;; Used by extensions (e.g. advisor) that need to invoke a model
       ;; OTHER than the active one without mutating agent state.
       ;; Accepts either "provider/model" or separate (provider, model-id) args.
         :resolveModel      (fn [provider-or-spec & [model-id]]
                              (let [registry (:provider-registry agent)
                                    [provider mid]
                                    (if model-id
                                      [(str provider-or-spec) (str model-id)]
                                      (let [parts (.split (str provider-or-spec) "/")]
                                        (if (> (count parts) 1)
                                          [(first parts) (.join (.slice parts 1) "/")]
                                          [nil (str provider-or-spec)])))]
                                (when (and provider ((:get registry) provider))
                                  ((:resolve registry) provider mid))))

       ;; ── Usage from an extension's own model call ────────
       ;; `resolveModel` above is deliberately side-effect-free, which left
       ;; every extension that calls a model of its own — advisor (and through
       ;; it small-model's supervisor and self-tune), handoff, spec_driven,
       ;; smart_compaction — invisible to every total. A benchmark arm making
       ;; six Opus-5 consults reported the same cost and token count as one
       ;; making none.
       ;;
       ;; `model-spec` is the caller's own "provider/model", NOT the agent's:
       ;; the loop prices with the agent's key, so routing this through that
       ;; path would bill a paid consult at a free local worker's rate.
       ;; `usage` is the AI SDK's usage object from generateText/streamText.
         :recordModelUsage  (fn [model-spec usage]
                              (let [store (:store agent)]
                                (when-let [e (and store (pricing/usage-event model-spec usage))]
                                  ((:dispatch! store) :extension-usage e))
                                nil))

       ;; ── Thinking level ──────────────────────────────────
         :getThinkingLevel  (fn [] @(:thinking-level agent))
         :setThinkingLevel  (fn [level]
                              (when-not (contains? #{"off" "minimal" "low" "medium" "high" "xhigh"} level)
                                (throw (js/Error. (str "Invalid thinking level: " level
                                                       ". Must be one of: off, minimal, low, medium, high, xhigh"))))
                              (reset! (:thinking-level agent) level))

       ;; ── Inter-extension events ──────────────────────────
         :events            (let [bus (:inter-events agent)]
                              #js {:on   (:on bus)
                                   :off  (:off bus)
                                   :emit (:emit bus)})

       ;; ── Global event bus emit (main agent bus) ──────────
       ;; Complements api.on/api.off which subscribe to the main bus.
       ;; Use api.emitGlobal to fire events that other extensions
       ;; subscribed to via api.on rather than api.events.on.
       ;; ── Compaction strategies ───────────────────────────
       ;; An extension supplies the PROMPTS compaction summarises with; the
       ;; split, validation and retry stay in core. Selected by settings
       ;; `compaction.strategy`. JS shape: {systemPrompt, buildUserPrompt(opts)}.
         :registerCompactionStrategy   (fn [name cfg]
                                         (compaction/register-strategy!
                                          name
                                          {:system-prompt     (when cfg (or (.-systemPrompt cfg) (aget cfg "system-prompt")))
                                           :build-user-prompt (when cfg (or (.-buildUserPrompt cfg) (aget cfg "build-user-prompt")))}))
         :unregisterCompactionStrategy (fn [name] (compaction/unregister-strategy! name))

         :emitGlobal        (fn [event data]
                              ;; The gate's own collect events decide what the
                              ;; model may do; an extension emitting one would be
                              ;; answering the question it is supposed to be
                              ;; asked. Refused, loudly.
                              (if (contains? gate-only-events (str event))
                                (dbg/warn "extensions" (str "emitGlobal refused: `" event
                                                            "` is a permission-gate event only the core may emit"))
                                ((:emit (:events agent)) event data)))
         ;; Only a mode with a submit path answers `turn_request`; anywhere else
         ;; the emit reaches nobody and the text is lost.
         :canStartTurn      (fn [] (pos? ((:handler-count (:events agent)) "turn_request")))

       ;; ── Flags ──────────────────────────────────────────────
       ;; The pending-argv lookup matters: extensions load (cli.cljs)
       ;; BEFORE resolve-ext-flags runs (cli.cljs), so an extension that
       ;; reads its own flag during activation would otherwise always see nil.
       ;; Applying the parsed argv value here makes getFlag correct as soon as
       ;; the flag is registered.
         :registerFlag     (fn [name config]
                             (let [type (or (when config (.-type config)) "boolean")]
                               (swap! (:flags agent) assoc name
                                      {:description (when config (.-description config))
                                       :type        type
                                       ;; Coerce the DEFAULT too, not just the
                                       ;; CLI value. desktop_notify passes
                                       ;; `:default (:enabled config)` straight
                                       ;; from settings.json, so
                                       ;; `{"enabled": "false"}` stored the
                                       ;; STRING "false" — truthy — and kept the
                                       ;; feature on. It is the only flag whose
                                       ;; default comes from user JSON, and the
                                       ;; only one that could carry a wrong type.
                                       :default     (coerce-flag-default
                                                     type
                                                     (when config (.-default config)))
                                       :value       (coerce-flag-value
                                                     type
                                                     (get (parse-ext-flag-argv) (ext-flag-short-name name) :absent))})))
         :unregisterFlag   (fn [name]
                             (swap! (:flags agent) dissoc name))
         :getFlag          (fn [name]
                             (when-let [flag (get @(:flags agent) name)]
                               (if (some? (:value flag))
                                 (:value flag)
                                 (:default flag))))
         :getGlobalFlag    (fn [full-name]
                             (when-let [flag (get @(:flags agent) full-name)]
                               (if (some? (:value flag))
                                 (:value flag)
                                 (:default flag))))

       ;; ── Token budget ───────────────────────────────────────
         :getTokenBudget    (fn []
                              ;; Model may be nil before login or string in tests.
                              (let [m        (:model (:config agent))
                                    model-id (cond
                                               (nil? m)    "unknown"
                                               (string? m) m
                                               :else       (or (.-modelId m) "unknown"))
                                    ;; Provider-qualified: a bare id is ambiguous
                                    ;; across providers and read whichever one
                                    ;; registered last, so headroom (which reads
                                    ;; this) could plan against another provider's
                                    ;; window for the same model name.
                                    window   ((:context-window (:model-registry agent))
                                              (model-info/config-model-key (:config agent)))
                                    state    @(:state agent)
                                    msgs-used (te/estimate-messages-tokens (:messages state))
                                    ;; Add a fixed overhead for system prompt + tool schemas.
                                    ;; These are sent on every request but not in state.messages,
                                    ;; so without this adjustment token_suite underestimates
                                    ;; how full the context is — causing it to miss the threshold
                                    ;; and letting the context exceed the provider's actual limit.
                                    ;; 6000 ≈ system-prompt (~1500) + 20 tool schemas (~4500).
                                    overhead 6000
                                    used     (+ msgs-used overhead)
                                    reserved (js/Math.floor (* window 0.3))]
                                #js {:contextWindow   window
                                     :inputBudget     (- window reserved)
                                     :tokensUsed      used
                                     :tokensRemaining (- window reserved used)
                                     :model           model-id}))

       ;; ── Model info ─────────────────────────────────────────
       ;; The active model as "<provider>/<model-id>", read from the agent
       ;; config — the one place BOTH cli resolution paths write it. Extensions
       ;; previously had to dig it out of the state atom, where the CLI records
       ;; it only on the early path (:base-model-spec) and never as :model,
       ;; because it assigns (.-model (:config agent)) directly rather than
       ;; calling setModel. small-model's per-model profiles depended on that
       ;; and went inert on any run that resolved late — editStrategy hid `edit`
       ;; on one task and not another in the same 3-trial run.
         :getActiveModelSpec (fn []
                               (let [cfg  (:config agent)
                                     m    (some-> cfg .-model)
                                     mid  (cond
                                            (nil? m)    nil
                                            (string? m) m
                                            :else       (or (some-> m .-modelId)
                                                            (some-> m .-id)))
                                     prov (aget cfg "active-provider-name")]
                                 (cond
                                   (and (seq (str prov)) (seq (str mid))) (str prov "/" mid)
                                   (seq (str mid)) (str mid)
                                   :else (str (:base-model-spec @(:state agent)) ""))))
         :getModelInfo      (fn [& [model-id]]
                              (let [m  (:model (:config agent))
                                    id (or model-id
                                           (cond
                                             (nil? m)    nil
                                             (string? m) m
                                             :else       (.-modelId m))
                                           "unknown")]
                                (clj->js ((:get (:model-registry agent)) id))))
         :registerModelInfo (fn [entries]
                              (let [converted (into {}
                                                    (map (fn [k]
                                                           [(str k)
                                                            {:context-window
                                                             (.-contextWindow (aget entries k))}])
                                                         (js/Object.keys entries)))]
                                ((:register (:model-registry agent)) converted)))

       ;; ── Settings access ────────────────────────────────────
         :getSettings       (fn []
                              ;; Guarded: `:settings` is not always a full
                              ;; settings manager — test harnesses and the
                              ;; loader smoke build minimal agents — and an
                              ;; extension asking for settings at activation
                              ;; time should get nil, not a TypeError that
                              ;; fails the whole load.
                              (let [sm (:settings agent)]
                                (when (and sm (fn? (:get sm)))
                                  ((:get sm)))))
         ;; The form every reader wants: the merged map, or one section of
         ;; it, never nil. Replaces the try/when/or ladders around
         ;; getSettings — which already never threw.
         ;; Loader-only: registers a manifest's `settings` block as defaults.
         ;; Not on the scoped api — an extension declares, it does not call.
         :registerSettingsDefaults (fn [m]
                                     (let [sm (:settings agent)]
                                       (when (and sm (fn? (:register-defaults! sm)))
                                         ((:register-defaults! sm) m))))
         :settings          (fn [& [section]]
                              (let [sm  (:settings agent)
                                    all (or (when (and sm (fn? (:get sm))) ((:get sm))) {})]
                                (if section (or (get all section) {}) all)))

       ;; ── Token estimation ───────────────────────────────────
         :estimateTokens    (fn [text] (te/estimate-tokens text))

       ;; ── UI hooks — populated when running in interactive mode ──
         :ui                #js {:available   false
                                 :showOverlay nil
                                 :setWidget   nil
                                 :clearWidget nil
                                 :confirm     nil
                                 :select      nil
                                 :input       nil
                                 :notify      nil
                                 :custom      nil
                                 :setEditorValue nil
                                 :getEditorValue nil}}))
