# GLUform Assistant for Android

The **GLUform Dev** Android test app can use a tool-capable model to plan and test a sequence of edits on the phone. The interaction follows the [SolidCraft agent chat guide](https://docs.solidcraft.io/guide/agent-chat.html). It replaces the numbered Agent test apps and updates in place once the [permanent signing key](GLUform-Signing.md) is set up. The older apps have separate storage. Save each design there as a new `.sc` file, open the copy here, and set up the model again.

## Connect a model

1. Tap **AI** and open **Settings**. The sheet appears below the canvas on a phone or alongside it on a wide display.
2. Choose the API format supported by your provider. Enter the full HTTPS endpoint and the model ID. Replace the example URL before entering the key if you use another host. The provider may bill you for API calls.
3. Enter a personal API key if required. **Remember on this device** is optional. Settings are encrypted with a key managed by Android Keystore in app-private storage excluded from backup. With the option off, the connection lasts for this session. **Forget** removes saved credentials. Changing the endpoint clears the key field.
4. Optional: tap **Test**. It sends one small paid request with the values on screen and no design data. It checks the key, model, output limit, streaming and tool support, or shows the provider's explanation. Then tap **Use provider**. Nothing is sent at startup or by **Use provider** itself. The phone talks to your provider directly. No nearby PC or GLUform server is required.

| API format | Example full endpoint | Key header |
| --- | --- | --- |
| Chat Completions | `https://api.openai.com/v1/chat/completions` | Authorization, Bearer |
| Responses | `https://api.openai.com/v1/responses` | Authorization, Bearer |
| Anthropic Messages | `https://api.anthropic.com/v1/messages` | x-api-key |

Use a model with native tool calling for edits. Use a vision-capable model for pictures. Other compatible hosts may use a different path. URLs containing credentials, query strings or fragments and HTTP redirects are rejected. Provider-specific adapters, desktop coding agents, arbitrary commands, shell access and file tools are outside this version.

## Work on a part

1. Open a design, finish any open sketch or tool, and tap **AI**. With **Picks** on, one visible body and no selection, **Only body** automatically references that body as #1. With multiple bodies, choose **Face**, **Body**, **Edge** or **Auto**, then tap the model. Choose **Clear** to start a new selection.
2. For a face try “Raise this face by 2 mm”. For a body try “Make a copy 40 mm along X”. For a new design try “Make a 40 × 30 × 5 mm box centered at the origin”.
3. Check the numbered picks and sharing controls before **Send**. **Read only** omits the editing tool and rejects returned tool calls. **Stop** cancels local processing of a request. An already sent request may still be processed or billed by the provider.
4. Review the operations and dimensions generated locally from the proposal. **Preview** computes a disposable model. Rotate, pan, pinch to zoom or double tap to fit. **Decline** leaves the design alone. **Apply** evaluates the approved steps together and commits only if every step succeeds. A changed design or selection invalidates a pending edit.
5. Use **Undo** to revert an approved group in one action. After a later edit, use the normal design history. Save imported Fusion geometry as a new `.sc` design. The source `.f3d` stays untouched.

### Automatic stages

With **Auto** on, the model can add a stage, revise its most recent stage, start over, or finish after reviewing the checked result. One stage starts with up to eight operations. The agent gets a fresh checkpoint after each stage. GLUform replays the whole draft against the original design on a temporary copy, returning numerical measurements and references to new geometry. A sketch can stay open between stages. It has to be closed before final review.

If a response gets cut off, GLUform discards all its edits. Auto tries a smaller stage of up to two operations once within the remaining budget. A second cutoff without progress pauses the draft. **Continue** requests one operation at a time. When a complete batch fails at a known later step, GLUform can check the earlier steps independently and keep them in the draft for review. Truncated replies never enter the model. Overlapping edit calls are rejected together. The app can answer up to four read-only lookups together. Each Auto send allows up to 12 provider calls. After 12 minutes GLUform stops starting calls and gives a request already in flight time to finish. Network and local CAD checks have separate timeouts. Replies are streamed, so a long reply can run for up to 10 minutes while data keeps arriving. Two minutes of silence ends the call. A reply that stops early is discarded, and nothing is retried automatically.

### Recover a paused job

- **Save .sc copy** exports the latest checked design through the indicated step without contacting the provider. Choose a new filename, then use **File → Open** to edit the copy. This works even when the original document is busy or the picks changed.
- **Review offline** shows the partial plan. Inspect the steps and use **Preview** before **Apply**. Only a closed, checked plan can be applied to the unchanged original design and matching picks. **Back** keeps the job paused. Applying ends that job, with one undo step. Unfinished work may be missing.
- **Retry local check** reuses a complete reply if its local trial was interrupted. **Finish sketch locally** adds only sketch.finish at your request and checks the result. Neither action contacts the model. Incomplete provider replies are never executed.
- **Continue** keeps the draft and asks the model for the next operation or review. It allows one billable request by default. Select Auto explicitly for up to 12. A timeout alone never triggers a paid retry. The provider may charge for a request sent before a timeout. No local recovery action can recover provider tokens.
- The latest successful closed stage in Auto has a separate private recovery file on the phone. **AI → Save .sc copy** remains available after restart without an API key. A newer closed stage replaces that file. Apply, Decline or Discard removes the corresponding recovery file. If a write fails, the previous copy remains available. Export a copy before starting another job. An open sketch, a received but unchecked reply and the conversation live only in memory. Recovery after a restart preserves the model through the exported step. To restart AI work on that file, send a new prompt with the remaining instructions. Agent 4 cannot import a paused job from an earlier app's private memory.

Tap **Auto** to use **Single request**. This limits each message to one provider call with a single complete proposal of up to 48 steps. Read only also uses one request.

### Try these requests

- On a cylinder 5 mm in diameter and 10 mm tall along Z, ask “Drill a centered 3 mm through-hole along Z.” The bore uses the body's bounding box center and one of the world axes. Its expected wall thickness is 1 mm. Use a specific point and direction for an off-center hole or a rotated cylinder.
- Select a part first and its cutting tool second, then ask “Subtract body 2 from body 1.” Review the targets and tool removal.
- Starting empty, ask “Sketch a centered 20 mm square on XY, extrude it 8 mm, and drill a centered 4 mm through-hole along Z.”

### Available tools

The app intersects the native design command policy with the current engine registry. It shows the count in a new chat. The catalog covers sketches and constraints, booleans, holes, extrusions, revolves, fillets, patterns, transforms, surfaces, sheet metal, components, joints, parameters and timeline edits. Support depends on the individual command, geometry, engine and model. Imported Fusion bodies do not restore the original Fusion feature timeline.

A staged proposal can use up to 32 picks and 192 operations in total, subject to payload and geometry limits. A later step can use a previous step's result. The model can look up command parameters and request measurements or a page of up to 24 faces or edges for a shared pick. Commands use numbered references such as `@1.body`, `@1.point`, `@1.normal` and `@step.1.sketch`. Native parameters and references are checked locally. Trials run on a copy. Review the entire proposal, including which parts are affected. A successful trial means the engine accepted the steps. Verify that the dimensions, location and resulting shape meet your intent.

The assistant cannot run scripts, operate the phone, choose files, export or send designs, change credentials or control the application's history. File operations and the final approval stay with you. Finish a sketch in progress before starting an AI request. An AI plan that opens a sketch must finish it within the proposal.

## Output, diagnostics and recovery

- Anthropic Messages and Responses default to 16,384 output tokens per reply. In **Settings** choose 4k, 6k, 8k, 16k or 32k to suit your provider. A higher maximum permits longer and potentially more expensive replies. Chat Completions keeps its provider-defined limit.
- With Anthropic Messages, a staged job marks its fixed instructions, command list, pictures and original request for the provider's prompt cache. The provider bills the first copy slightly above the normal input price and repeats at a discount. The local diagnostics show `cacheWriteTokens` and `cachedTokens`. A stage's changing measurements are never marked.
- When a request is rejected, the chat or Settings shows a short explanation and the provider's own message with the key removed. Diagnostics record only the HTTP status and a known error type.
- The AI computes temporary changes, previews and the preparation of approved edits on a dedicated worker. Stop requests cooperative cancellation. A 90-second native job timeout prevents further automatic work on a slow trial. Some calculations may take longer to stop. GLUform waits for the worker to finish before admitting another job.
- Background autosave writes a copy of the committed design without replacing the current file, changing its revision or committing the AI draft. It still uses the usual recovery and file-open checks. If the app leaves the foreground while an approved edit is being prepared, return to the design and tap Apply again. The separate offline draft never replaces the usual autosave.
- The local diagnostics export includes AI round and stage counts, configured reply limit, reported token usage, stop category, HTTP status, timings, retries and CAD outcomes. Missing usage is recorded as -1. These AI events omit prompt text, credentials, images, provider hosts, model names, parameters, raw errors and response content. Review the full diagnostics export before sharing it.

## Data sent on Send

| Control | Shared data |
| --- | --- |
| Prompt | Your request, current model ID, system instructions and tool definitions when editing is enabled |
| Chat history, initially on | Up to six recent text exchanges and edit outcomes. Previous images are excluded. Text can contain details from earlier attachments. |
| Picks, initially on | Numbered selections including the sole visible body when there is no explicit pick. Shares mesh sizes, applicable hit points and normals. Tool lookups and stage checks can also share numeric geometry and measurements of those parts and newly created bodies. |
| Dimensions, initially off | Visible bounds and counts, bounds of shared bodies and recent sketch and timeline IDs, types and numeric details. Read only can include measurements of a single shared part. Mesh estimates can differ from exact geometry. |
| Auto, initially on | Up to 12 billable requests for a new Auto job. Continue defaults to one request. A follow-up can repeat the original inputs, including images, with command help, geometry, or a failed proposal and a correction request. Turn this off for one request. |
| View, initially off | A JPEG of the CAD surface for this turn |
| Photo, initially empty | A selected PNG, JPEG or WebP of up to 16 MiB, resized and re-encoded as JPEG |

The original CAD file, native command log and file paths are excluded from automatically generated context. Review anything you type or attach. Provider retention and billing depend on that service. The chat keeps up to 48 entries in memory and clears on a new document, a connection change or **New chat**. Hiding the panel keeps the conversation and any pending review.

### Guitar demo

The automated fixture uses synthetic model replies and the desktop CAD bridge to build a concept with a periodic spline, a 45 mm extrusion, two rectangular 72 × 40 × 20 mm pickup recesses, and a 56 mm wide neck recess 16 mm deep. It simulates a cut-off response, verifies the cavity depths, previews, applies, undoes, redoes, saves and reopens the result. It exercises the assistant without contacting a provider. The demo has provisional dimensions. Confirm the actual neck heel, fret layout, bridge, saddle compensation, pickup sizes and mounting hardware before planning any machining.

## Verification

- Run the Android JVM suite including `AssistantTest` and `FusionInputTest`, the native library tests and the Fusion integration suite. Use the fixtures in [GLUform-F3D.md](GLUform-F3D.md).
- On the Fold, test both displays, rotation, the keyboard, chat visibility, preview dismissal and cancellation during a request. Verify provider changes and the optional saved-key round trip without logging secrets.
- Start with a disposable part. Verify a text-only request, one proposed edit, a declined edit and a complete undo. Change picks while a request is pending. Confirm the stale proposal cannot apply. Test timeout, denied access, malformed output and loss of connectivity.
- For real designs over 100 MB, check device memory at import and preview, body count, accessible Move / Copy fields, a face pull, Save As, autosave recovery and reopening with the original archive removed. A temporary preview may use substantial additional memory.

## Backlog

- [ ] **Live AI modeling** — Animate the actual checked sketch, extrusion and cut operations on a temporary canvas as stages arrive. Show provider waits separately, preserve the last checked view on a pause or timeout, support skipping animation separately from stopping the job, and keep Apply explicit. Fall back to a static stage preview on large designs.
