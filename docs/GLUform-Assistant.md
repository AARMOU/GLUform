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

## Make or change a part

1. Tap **AI** and choose **Make something new**, **Change this part** or **Ask a question**. To change a part, tap it first.
2. Describe it. **More options** explains what a tap selects and what is shared.
3. Tap **See plan and price**. For a new or bigger part Claude writes a short plan, which is one small paid call. Small changes skip it and the price is free. Correct the plan in your own words at no cost.
4. Tap **Start building**. Checked steps appear above as a preview. The screen shows the cost so far next to the estimate.
5. When it is ready, tap **Add to my design**, or describe what should be different. Nothing is added before that. One **Undo** removes the whole change.

### While it works

- You can use other apps or turn the screen off. A notification shows progress and has **Stop and keep work**. Another tells you when the part is ready or the job needs you. Android allows this kind of background work for six hours a day.
- The design can't be edited until the job ends or you stop it, because an edit would make the paid result unusable. Saving is allowed.
- There is no limit on calls or cost. Going over the estimate shows a message and the job continues. It pauses only if the same step fails three times, if eight calls in a row add nothing new, if two replies in a row are cut off, or if the connection drops twice on the same call.
- A call that drops halfway may be billed. It is repeated once. Waiting for a connection costs nothing.

### Saved AI work

- Every job has its own private folder: the design it started from, your request, the plan, every checked step and the cost. A paid reply is saved before its local check starts.
- If Android ends the app, open the job from **Saved AI work**. GLUform opens the job's own starting design and checks the saved steps again for free. A call that was out at that moment is counted as an estimate.
- Unfinished and unused jobs stay until you delete them. After that, GLUform keeps the last five jobs you added and the last twenty answers.
- **Use what's done** reviews the checked steps of a paused job without another call. **Save as .sc** writes them as a separate design.

### Prices

- Costs come from the token counts Anthropic returns and its list prices, stored in `Costs.kt` with the date they were checked. An interrupted call is estimated and labelled. Other providers and unknown models show calls without a price.
- The first estimates use measurements from two real jobs. After three finished jobs on a model, estimates use your own history. It stays on the phone and holds no prompts or part names.
- Settings shows this month and all time. Claude Console has the exact bill.

### Available tools

The app intersects the native design command policy with the current engine registry. It shows the count in a new chat. The catalog covers sketches and constraints, booleans, holes, extrusions, revolves, fillets, patterns, transforms, surfaces, sheet metal, components, joints, parameters and timeline edits. Support depends on the individual command, geometry, engine and model. Imported Fusion bodies do not restore the original Fusion feature timeline.

A staged proposal can use up to 32 picks and 192 operations in total, subject to payload and geometry limits. A later step can use a previous step's result. The model can look up command parameters and request measurements or a page of up to 24 faces or edges for a shared pick. Commands use numbered references such as `@1.body`, `@1.point`, `@1.normal` and `@step.1.sketch`. Native parameters and references are checked locally. Trials run on a copy. Review the entire proposal, including which parts are affected. A successful trial means the engine accepted the steps. Verify that the dimensions, location and resulting shape meet your intent.

The assistant cannot run scripts, operate the phone, choose files, export or send designs, change credentials or control the application's history. File operations and the final approval stay with you. Finish a sketch in progress before starting an AI request. An AI plan that opens a sketch must finish it within the proposal.

## Diagnostics

- The AI entries hold counts, token usage, timings, error types and results. They leave out prompts, keys, pictures, model names and provider messages. Look over an export before sharing it.
- Local checks run on their own worker with a five minute limit, so a slow part is not lost.

## What is sent

Your words, the instructions and command list, and numbered sizes of the parts you selected. Optional switches add the design's overall sizes, a picture of the 3D view, a photo, and up to four recent questions or results. Design files, file names and part names stay on the phone. How long the provider keeps requests depends on the provider.

### Guitar demo

The automated fixture uses synthetic model replies and the desktop CAD bridge to build a concept with a periodic spline, a 45 mm extrusion, two rectangular 72 × 40 × 20 mm pickup recesses, and a 56 mm wide neck recess 16 mm deep. It simulates a cut-off response, verifies the cavity depths, previews, applies, undoes, redoes, saves and reopens the result. It exercises the assistant without contacting a provider. The demo has provisional dimensions. Confirm the actual neck heel, fret layout, bridge, saddle compensation, pickup sizes and mounting hardware before planning any machining.

## Checks in every build

- `JobInterruptionTest` ends a job at every save, request and local check, then resumes it from the files alone.
- `ProviderStreamTest` plays slow, dropped, rejected and stopped replies over a local socket.
- `CostsTest` compares prices and estimates with two real jobs.
- `DeviceCheck` uses the real app and CAD engine on an emulator at the unfolded and cover sizes of a Galaxy Z Fold 6. It types with the keyboard open, leaves the app during a job, loses a connection, comes back, adds the part, undoes it and opens it again from saved work.

An emulator can't show how a Samsung phone manages its battery. Try one small job on the phone, switch apps halfway, and check that it finishes.

## Backlog

- [ ] Tell Claude more precisely why a step failed, without part names.
- [ ] Put help for common commands in the cached instructions, so fewer calls are lookups.
- [ ] Find out why local checks slow down on longer parts.
- [ ] Economy, Standard and Careful settings.
