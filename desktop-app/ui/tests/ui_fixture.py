"""Browser-only regression test of built Desktop UI with synthetic Tauri IPC.

This test cannot execute native commands or contact a model/provider. It is not
Windows WebView2, physical desktop, model-inference, or native acceptance.
"""
import argparse
import hashlib
import json
import struct
import threading
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

EXPECTED_BROWSER = "151.0.7922.34"
WIDE = (1280, 800)
NARROW = (680, 640)
ATTACHMENT_SHORT = (480, 420)
EXPECTED_SCREENSHOTS = {
    "chat-dark-en.png": WIDE,
    "agent-dark-en.png": WIDE,
    "agent-held-draft-dark-en.png": WIDE,
    "models-dark-en.png": WIDE,
    "tools-dark-en.png": WIDE,
    "settings-light-en.png": WIDE,
    "chat-light-en.png": WIDE,
    "settings-light-ar.png": WIDE,
    "chat-narrow-light-ar.png": NARROW,
}

# Read-only fixture responses plus fake process-local preference/chat updates.
ALLOWED_CALLS = {
    "get_app_config",
    "save_app_config",
    "check_system_health",
    "local_chat_model_selected",
    "local_chat_model_discover",
    "local_chat_model_select",
    "local_chat_model_test",
    "local_chat_list",
    "local_chat_temporary_new",
    "local_chat_attachment_add",
    "local_chat_attachment_remove",
    "local_chat_temporary_close",
    "local_chat_new",
    "local_chat_archive",
    "local_chat_stream_reserve",
    "local_chat_stream_start",
    "local_chat_stream_cancel",
    "local_chat_stream_receipt",
    "local_chat_stream_reconcile",
    "plugin:event|listen",
    "plugin:event|unlisten",
}

MOCK = r"""
(() => {
 const defaults = {language:"en", mode:"dry_run", fast_router_enabled:true, disable_thinking:true, omniparser_url:"", disabled_tools:[], backend:"ollama", ollama_url:"https://legacy-agent.invalid", ollama_model:"fixture-local:2b", openai_api_key_saved:true, bridge_running:false};
 let config = {...defaults};
 let chatModel = defaults.ollama_model, chatDiscovered = false;
 let holdInitialSelection = sessionStorage.getItem("fixture-held-initial-chat-selection")!=="1";
 sessionStorage.setItem("fixture-held-initial-chat-selection","1");
 let failInitialHistory = sessionStorage.getItem("fixture-fail-initial-history")==="1";
 sessionStorage.removeItem("fixture-fail-initial-history");
 const emptyInitialHistory = sessionStorage.getItem("fixture-empty-initial-history")==="1";
 const sessions = emptyInitialHistory ? [] : [
   {id:1,title:"Project discussion",messages:[{role:"user", content:"Explain the difference between local and remote inference."},{role:"assistant",content:"Local inference executes on your computer. Remote inference sends approved inputs to a provider. The interface must report which runtime it actually uses."}],last_omitted_pairs:0},
   {id:2,title:"مراجعة المشروع",messages:[{role:"user",content:"ما الذي يجب اختباره؟"},{role:"assistant",content:"اختبر الواجهة والسياق ومسار الاستدلال قبل نشر أي إصدار."}],last_omitted_pairs:1}
 ];
 let nextTemporary=2**52, nextAttachment=0, nextSession=emptyInitialHistory?0:2, nextRequest=0, failNext=true;
 let stream=null, lastReceipt=null, callbackId=0, previousDelivery=null;
 const callbacks=new Map();
 const controls={mode:"normal", reserveResume:null, startResume:null, lostResultResume:null, advancePreview:null,
   lostReturned:null, lateDelivered:null, buttonClicks:[], submitCount:0, submits:[],
   holdNextConfig:false, failNextConfig:false, configResume:null, failNextArchive:false, failNextHistoryReload:false,
   selectionResume:null, selectionReturned:false, mismatchedTestOnce:false, failNextCreate:false,
   receiptReloadMismatch:null,
   archives:[],
   savedMode() {return config.mode;}, savedEndpoint() {return config.ollama_url;},
   savedAgentModel() {return config.ollama_model;}, savedChatModel() {return chatModel;},
   release(key) {if(controls[key]) controls[key]();},
   late() {if(previousDelivery) controls.lateDelivered=previousDelivery();},
   currentTicket() {return stream ? structuredClone(stream.ticket) : null;},
   state() {return {ticket:controls.currentTicket(),started:stream?.started??null,cancelled:stream?.cancelled??null,
     gate:!!controls.startResume,lastReceipt:structuredClone(lastReceipt),lostReturned:controls.lostReturned,lateDelivered:controls.lateDelivered};},
   turns(id) { return sessions.find(s=>s.id===id)?.messages.length; }
 };
 // Only bounded synthetic button metadata and ticket state; no input content.
 document.addEventListener("click", (event)=>{
   const button=event.target instanceof Element ? event.target.closest("button") : null;
   controls.buttonClicks.push({label:button?.getAttribute("aria-label")??null,button:!!button,trusted:event.isTrusted});
   if(controls.buttonClicks.length>8) controls.buttonClicks.shift();
 },true);
 document.addEventListener("submit", (event)=>{
   controls.submitCount++;
   controls.submits.push({label:event.submitter?.getAttribute("aria-label")??null,hasSubmitter:!!event.submitter});
   if(controls.submits.length>8) controls.submits.shift();
 },true);
 window.__fixtureStream=controls;
 const waitFor=(key)=>new Promise(resolve=>{controls[key]=()=>{controls[key]=null;resolve();};});
 const same=(a,b)=>a && b && a.session_id===b.session_id && a.request_id===b.request_id;
 const finish=(request,outcome)=>{
   if(request!==stream) throw new Error("Fixture rejects stale finish");
   lastReceipt={ticket:request.ticket,outcome}; stream=null; return structuredClone(lastReceipt);
 };
 const evidence=new Map();
 const calls=[], syntheticChatCalls=[];
 window.__fixtureCalls=calls;
 window.__fixtureChatCalls=syntheticChatCalls;
 window.__TAURI_INTERNALS__={
  transformCallback:(fn)=>{const id=++callbackId;callbacks.set(id,fn);return id;}, unregisterCallback:(id)=>callbacks.delete(id),
  invoke:async(cmd,args={})=>{
   calls.push(cmd);
   if(cmd.startsWith("local_chat_") && cmd !== "local_chat_list") syntheticChatCalls.push({cmd,args:JSON.parse(JSON.stringify(args))});
   const target=sessions.find(s=>s.id===args.sessionId);
   switch(cmd) {
    case "get_app_config": return structuredClone(config);
    case "save_app_config": {
      const hold = controls.holdNextConfig, fail = controls.failNextConfig;
      controls.holdNextConfig=false; controls.failNextConfig=false;
      if(hold) await waitFor("configResume");
      if(fail) throw new Error("Synthetic settings save failed");
      for(const k of ["language","mode","backend"]) if(args[k]!==undefined) config[k]=args[k];
      if(args.ollamaModel!==undefined) config.ollama_model=args.ollamaModel;
      if(args.ollamaUrl!==undefined) config.ollama_url=args.ollamaUrl;
      return null;
    }
    case "check_system_health": return {safe_mode:true,windows_mcp_cmd:"",ollama_reachable:null,mcp_servers:[]};
    case "local_chat_model_selected": {
      const selected=chatModel;
      if(holdInitialSelection) {holdInitialSelection=false; await waitFor("selectionResume"); controls.selectionReturned=true;}
      return selected;
    }
    case "local_chat_model_discover": chatDiscovered=true; return ["fixture-local:2b","fixture-local:4b"];
    case "local_chat_model_select": {
      if(stream || !chatDiscovered || !["fixture-local:2b","fixture-local:4b"].includes(args.model))
        throw new Error("Fixture refuses stale model selection");
      chatModel=args.model;
      return chatModel;
    }
    case "local_chat_model_test": {
      if(stream || !chatModel || args.expectedModel!==chatModel || !Number.isSafeInteger(args.requestId) || args.requestId<=0)
        throw new Error("Fixture refuses overlapping or stale model test");
      const mismatch=controls.mismatchedTestOnce;
      controls.mismatchedTestOnce=false;
      return {model:args.expectedModel,request_id:mismatch?args.requestId+1:args.requestId,success:true,latency_ms:1,message:"Synthetic local Chat receipt."};
    }
    case "local_chat_list":
      if(controls.failNextHistoryReload) {controls.failNextHistoryReload=false;throw new Error("Synthetic authoritative reload failed");}
      if(failInitialHistory) {failInitialHistory=false; throw new Error("Synthetic initial history read failed");}
      if(controls.receiptReloadMismatch) {
        // Corrupt only the synthetic authoritative DTO; the committed stored
        // history and exact current receipt remain unchanged.
        const copy=structuredClone(sessions);
        const candidate=copy.find(s=>s.id===controls.receiptReloadMismatch.session);
        const offset=controls.receiptReloadMismatch.offset;
        if(!candidate || candidate.temporary || candidate.messages.length!==offset+4)
          throw new Error("Synthetic receipt mismatch requires the exact saved history and later pair");
        if(controls.receiptReloadMismatch.kind==="prefix") candidate.messages[0].content="Synthetic changed prefix";
        else if(controls.receiptReloadMismatch.kind==="committed_user") candidate.messages[offset].content="Synthetic changed committed input";
        else if(controls.receiptReloadMismatch.kind==="odd_suffix") candidate.messages.pop();
        else if(controls.receiptReloadMismatch.kind==="blank_suffix") candidate.messages[offset+3].content="  ";
        else throw new Error("Invalid synthetic receipt mismatch");
        return copy;
      }
      return structuredClone(sessions);
    case "local_chat_new": {
      if(controls.failNextCreate) {controls.failNextCreate=false;throw new Error("Synthetic conversation creation failed");}
      const session={id:++nextSession,title:"",messages:[],last_omitted_pairs:0};
      sessions.push(session); return structuredClone(session);
    }
    case "local_chat_archive": {
      if(!target || target.temporary || stream) throw new Error("Fixture refuses unsafe archive");
      if(controls.failNextArchive) {controls.failNextArchive=false;throw new Error("Synthetic archive failure");}
      controls.archives.push(structuredClone(target));
      sessions.splice(sessions.indexOf(target),1);
      return {session_id:target.id,archive_name:"fixture-conversation-"+target.id+".json",archive_directory:"C:\\fixture-private\\archives"};
    }
    case "local_chat_temporary_new": {
      if(controls.failNextCreate) {controls.failNextCreate=false;throw new Error("Synthetic conversation creation failed");}
      const session={id:nextTemporary++,title:"",messages:[],last_omitted_pairs:0,temporary:true,attachments:[],last_attachment:null};
      sessions.push(session); return structuredClone(session);
    }
    case "local_chat_attachment_add": {
      if(!target?.temporary || !/\.txt$/i.test(args.basename) || args.bytes.length>16384 || target.attachments.length>=4) throw new Error("Fixture rejects attachment");
      const reference={session_id:target.id,attachment_id:++nextAttachment};
      evidence.set(reference.attachment_id,new TextDecoder().decode(new Uint8Array(args.bytes)));
      target.attachments.push({reference,basename:args.basename,kind:"plain_text",source_bytes:args.bytes.length,text_bytes:args.bytes.length});
      return structuredClone(target);
    }
    case "local_chat_stream_reserve": {
      if (stream || !target || !args.trustedOllama || args.selectedModel!==chatModel) throw new Error("Fixture refuses reservation");
      if (controls.mode==="externalAppendBeforeReserve" || controls.mode==="externalAppendBeforeReserveReloadFail") {
        // Simulate a cooperating app writing the identical user text
        // after this renderer's last authoritative read, before reserve.
        if(target.temporary) throw new Error("Fixture expected durable conversation");
        const failedReload=controls.mode==="externalAppendBeforeReserveReloadFail";
        target.messages.push({role:"user",content:args.input},{role:"assistant",content:failedReload?"External reply after failed reload":"Intervening external reply"});
        controls.failNextHistoryReload=failedReload;
        controls.mode="normal";
      }
      if (!Array.isArray(args.expectedMessages) || args.expectedMessages.length!==target.messages.length ||
          args.expectedMessages.some((message,i)=>message.role!==target.messages[i].role || message.content!==target.messages[i].content))
        throw "LOCAL_CHAT_HISTORY_STALE";
      if (args.attachment && (!target.temporary || args.attachment.session_id!==target.id || !target.attachments.some(a=>a.reference.attachment_id===args.attachment.attachment_id))) throw new Error("Fixture refuses stale/cross-session attachment");
      const ticket={session_id:target.id,request_id:++nextRequest};
      const request={ticket, target, input:args.input, attachment:args.attachment, started:false,cancelled:false,mode:controls.mode};
      stream=request;
      if(request.mode==="holdReserve") await waitFor("reserveResume");
      return structuredClone(ticket);
    }
    case "local_chat_stream_start": {
      if(!stream || !same(args.ticket,stream.ticket) || stream.started) throw new Error("Fixture refuses stale start");
      const request=stream; request.started=true;
      const encoded=typeof args.channel==="string" ? args.channel : args.channel.toJSON();
      if(!/^__CHANNEL__:\d+$/.test(encoded)) throw new Error("Expected real Tauri Channel serialization");
      const deliver=callbacks.get(Number(encoded.split(":")[1]));
      if(!deliver) throw new Error("Expected registered Tauri Channel callback");
      let index=0, sequence=0;
      const delta=(text)=>deliver({message:{ticket:request.ticket,sequence:++sequence,text},index:index++});
      const end=()=>{const finalIndex=index++;previousDelivery=()=>{deliver({message:{ticket:request.ticket,sequence:sequence+1,text:"STALE_NATIVE_PREVIEW"},index:finalIndex});return structuredClone(request.ticket);};deliver({end:true,index:finalIndex});};
      if(request.target.temporary && failNext) {
        failNext=false; finish(request,"failed"); end(); throw new Error("Synthetic failed generation");
      }
      if(request.mode==="holdMetadata") await waitFor("startResume");
      if(request.cancelled) { finish(request,"cancelled");end();throw new Error("Synthetic cancelled"); }
      if(request.mode==="emptyLengthLimited") {
        finish(request,"length_limited"); end();
        throw new Error("Local model reached its response limit (512 prediction tokens); reply was not saved.");
      }
      delta("Synthetic partial");
      if(request.mode==="holdPreview") {
        controls.advancePreview=()=>delta(" more");
        await waitFor("startResume");
        controls.advancePreview=null;
      }
      if(request.cancelled) { finish(request,"cancelled");end();throw new Error("Synthetic cancelled"); }
      if(request.mode==="lengthLimited") {
        delta(" capped"); finish(request,"length_limited"); end();
        throw new Error("Local model reached its response limit (512 prediction tokens); reply was not saved.");
      }
      const text=request.attachment ? evidence.get(request.attachment.attachment_id) : null;
      const answer=text ? (request.mode==="staleAttachmentResult" ? "Synthetic repeated reply: "+text : "Synthetic reply: "+text) :
        request.mode==="staleReviewedSend" ? "Synthetic reply to reviewed history" :
        request.mode==="staleReloadReviewedSend" ? "Synthetic reply after explicit reload" :
        request.mode.startsWith("lostErrorExternalAppend") ? "Original committed reply: "+request.input : "No directly selected file";
      // Preview deliberately differs from authoritative reply: never persist
      // UI-assembled stream text when the real final session is returned.
      delta(" continuation");
      const item=request.target;
      const oldSession=request.mode==="staleAttachmentResult" ? structuredClone(item) : null;
      item.title=item.title || request.input;
      item.messages.push({role:"user",content:request.input},{role:"assistant",content:answer});
      item.last_attachment=request.attachment ? {reference:request.attachment,included_text_bytes:new TextEncoder().encode(text).length,source_text_bytes:new TextEncoder().encode(text).length} : null;
      const receipt=finish(request,"committed"); end();
      const result={receipt,session:structuredClone(item)};
      if(request.mode==="mismatchedAttachmentResult") {
        if(!request.attachment || !result.session.last_attachment) throw new Error("Synthetic mismatch requires attached turn");
        // Corrupt only the returned DTO, never native/mock authoritative state.
        result.session.last_attachment.reference.attachment_id++;
      }
      if(request.mode==="staleAttachmentResult") {
        if(!oldSession || !request.attachment || oldSession.messages.at(-2)?.content!==request.input ||
          oldSession.last_attachment?.reference.session_id!==request.attachment.session_id ||
          oldSession.last_attachment?.reference.attachment_id!==request.attachment.attachment_id ||
          oldSession.last_attachment?.source_text_bytes!==item.last_attachment?.source_text_bytes ||
          oldSession.last_attachment?.included_text_bytes!==item.last_attachment?.included_text_bytes)
          throw new Error("Synthetic stale DTO requires repeated attached question and identical file receipt");
        // The current committed ticket and authoritative state are valid,
        // but the returned DTO is an exact snapshot from the previous turn.
        result.session=oldSession;
      }
      if(request.mode==="lostResult") {
        await waitFor("lostResultResume");
        controls.lostReturned=structuredClone(request.ticket);
      }
      if(["lostErrorExternalAppend","lostErrorExternalAppendPrefixMismatch","lostErrorExternalAppendOffsetMismatch",
          "lostErrorExternalAppendOddSuffix","lostErrorExternalAppendBlankSuffix"].includes(request.mode)) {
        if(item.temporary || request.attachment || item.messages.length<4)
          throw new Error("Synthetic post-commit append requires saved conversation with prefix");
        const offset=item.messages.length-2;
        // A second instance appends only after finish() releases the original
        // native/mock ticket. The native receipt still identifies original
        // commit; the later pair shares no ticket or renderer submit.
        const kind=request.mode==="lostErrorExternalAppendPrefixMismatch" ? "prefix" :
          request.mode==="lostErrorExternalAppendOffsetMismatch" ? "committed_user" :
          request.mode==="lostErrorExternalAppendOddSuffix" ? "odd_suffix" :
          request.mode==="lostErrorExternalAppendBlankSuffix" ? "blank_suffix" : null;
        item.messages.push({role:"user",content:kind ? request.input : "External later question"},
          {role:"assistant",content:"External later reply: "+request.input});
        if(kind) controls.receiptReloadMismatch={session:item.id,offset,kind};
        throw new Error("Synthetic response lost after commit plus external append");
      }
      if(request.mode==="lostError") throw new Error("Synthetic response lost after commit");
      return result;
    }
    case "local_chat_stream_cancel": {
      if (same(lastReceipt?.ticket,args.ticket)) return {state:"finished",outcome:lastReceipt.outcome};
      if (!same(stream?.ticket,args.ticket)) return {state:"not_current"};
      const request=stream;
      if(request.cancelled) return {state:"already_requested"};
      request.cancelled=true;
      if(!request.started) finish(request,"cancelled");
      else if(request.mode!=="holdMetadata") controls.release("startResume");
      return {state:"accepted"};
    }
    case "local_chat_stream_receipt":
      return same(lastReceipt?.ticket,args.ticket) ? structuredClone(lastReceipt) : null;
    case "local_chat_stream_reconcile":
      if(same(stream?.ticket,args.ticket) && stream.started) throw new Error("Synthetic active store busy");
      return same(lastReceipt?.ticket,args.ticket) ? structuredClone(lastReceipt) : null;
    case "local_chat_attachment_remove": {
      if(!target?.temporary || args.reference.session_id!==target.id || !target.attachments.some(a=>a.reference.attachment_id===args.reference.attachment_id)) throw new Error("Fixture refuses stale/cross-session removal");
      target.attachments=target.attachments.filter(a=>a.reference.attachment_id!==args.reference.attachment_id);
      evidence.delete(args.reference.attachment_id);
      return structuredClone(target);
    }
    case "local_chat_temporary_close": {
      if(!target?.temporary) throw new Error("Fixture refuses closing durable conversation");
      for(const attachment of target.attachments) evidence.delete(attachment.reference.attachment_id);
      sessions.splice(sessions.indexOf(target),1);
      return null;
    }
    case "plugin:event|listen": return 1;
    case "plugin:event|unlisten": return null;
    default: throw new Error("Synthetic fixture blocks native command: "+cmd);
   }
  }
 };
})()
"""


def verify_screenshots(output):
    files = sorted(output.iterdir())
    assert {p.name for p in files} == set(EXPECTED_SCREENSHOTS), "Unexpected/missing screenshot"
    manifest = []
    for path in files:
        assert path.is_file() and not path.is_symlink()
        data = path.read_bytes()
        assert 1024 <= len(data) <= 4 * 1024 * 1024, path.name
        assert data[:8] == b"\x89PNG\r\n\x1a\n" and data[12:16] == b"IHDR", path.name
        assert struct.unpack(">II", data[16:24]) == EXPECTED_SCREENSHOTS[path.name], path.name
        manifest.append({
            "file": path.name,
            "size_bytes": len(data),
            "sha256": hashlib.sha256(data).hexdigest(),
            "viewport": EXPECTED_SCREENSHOTS[path.name],
        })
    return manifest


def require_computed_contrast(locator, theme_token, minimum, receipt_label, property_name="color"):
    """Check actual rendered token, including alpha-composited ancestor backgrounds."""
    expect(locator).to_be_visible()
    result = locator.evaluate(
        r"""(node, options) => {
          const parse = (value) => {
            const match = value.match(/^rgba?\(\s*([0-9.]+),\s*([0-9.]+),\s*([0-9.]+)(?:,\s*([0-9.]+))?\s*\)$/);
            if (!match) throw new Error("Unexpected computed color");
            return [Number(match[1]), Number(match[2]), Number(match[3]), match[4] === undefined ? 1 : Number(match[4])];
          };
          const over = (top, bottom) => {
            const a = top[3] + bottom[3] * (1 - top[3]);
            return a === 0 ? [0, 0, 0, 0] : [0, 1, 2].map(i =>
              (top[i] * top[3] + bottom[i] * bottom[3] * (1 - top[3])) / a).concat(a);
          };
          let bg = [0, 0, 0, 0];
          for (let el = node; el; el = el.parentElement) {
            const css = getComputedStyle(el);
            if (Number(css.opacity) !== 1 || css.backgroundImage !== "none")
              throw new Error("Unexpected opacity or background image in contrast target");
            bg = over(bg, parse(css.backgroundColor));
          }
          const fg = parse(getComputedStyle(node).getPropertyValue(options.property));
          const token = getComputedStyle(document.documentElement).getPropertyValue(options.token).trim().split(/\s+/).map(Number);
          if (bg[3] < 0.999 || fg[3] !== 1 || token.length !== 3 ||
              !token.every((value, i) => value === fg[i])) throw new Error("Expected opaque themed contrast target");
          const luminance = (rgb) => rgb.slice(0, 3).map(v => v / 255)
            .map(v => v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4)
            .reduce((sum, value, i) => sum + value * [0.2126, 0.7152, 0.0722][i], 0);
          const values = [luminance(fg), luminance(bg)].sort((a, b) => b-a);
          return {ratio:(values[0]+0.05)/(values[1]+0.05),fg,bg};
        }""",
        {"token": theme_token, "property": property_name},
    )
    assert result["ratio"] >= minimum, result
    print(f"DESKTOP_UI_REVIEW_CONTRAST {receipt_label} {result['ratio']:.2f}")


def review_ui_regressions(browser, url, http_route, websocket_route, errors):
    """Isolated synthetic contexts for review findings; no new screenshot artifact."""
    checks = []
    calls = []

    def open_page(empty=False, fail_history=False):
        context = browser.new_context(
            viewport={"width": WIDE[0], "height": WIDE[1]},
            color_scheme="dark", device_scale_factor=1,
            service_workers="block", locale="en-US", timezone_id="UTC",
        )
        try:
            prefix = "sessionStorage.setItem('fixture-held-initial-chat-selection','1');"
            if empty:
                prefix += "sessionStorage.setItem('fixture-empty-initial-history','1');"
            if fail_history:
                prefix += "sessionStorage.setItem('fixture-fail-initial-history','1');"
            context.add_init_script(prefix + MOCK)
            context.route("**/*", http_route)
            context.route_web_socket("**/*", websocket_route)
            page = context.new_page()
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(url, wait_until="domcontentloaded")
            expect(page.get_by_role("heading", name="Chat", exact=True)).to_be_visible()
            expect(page.get_by_role("textbox", name="Message", exact=True)).to_be_enabled()
            return context, page
        except BaseException:
            context.close()
            raise

    def nav(page, label):
        page.get_by_role("navigation", name="Workspaces").get_by_role("button", name=label, exact=True).click()

    def theme(page, name):
        nav(page, "Settings")
        page.get_by_role("button", name=name, exact=True).click()
        expect(page.locator("html")).to_have_attribute("data-theme", name.lower())
        nav(page, "Chat")

    for temporary in (False, True):
        context, page = open_page(empty=True)
        try:
            message = page.get_by_role("textbox", name="Message", exact=True)
            history = page.locator(".chat-history-list")
            expect(history.get_by_role("button")).to_have_count(0)
            initial = "  Initial unsent draft\nsecond line  "
            message.fill(initial)
            start_label = "Temporary file chat" if temporary else "New conversation"
            first_command = "local_chat_temporary_new" if temporary else "local_chat_new"
            second_command = "local_chat_new" if temporary else "local_chat_temporary_new"
            page.evaluate("window.__fixtureStream.failNextCreate=true")
            page.get_by_role("button", name=start_label, exact=True).click()
            expect(page.get_by_role("alert")).to_contain_text("Synthetic conversation creation failed")
            expect(message).to_have_value(initial)
            expect(history.get_by_role("button")).to_have_count(0)
            page.get_by_role("button", name=start_label, exact=True).click()
            first_label = "[Temporary] Untitled conversation" if temporary else "Untitled conversation"
            second_label = "Untitled conversation" if temporary else "[Temporary] Untitled conversation"
            first = history.get_by_role("button", name=first_label, exact=True)
            expect(first).to_have_attribute("aria-current", "true")
            expect(message).to_have_value(initial)

            # Creating another conversation from an existing selection never moves its draft.
            other = "New conversation" if temporary else "Temporary file chat"
            page.get_by_role("button", name=other, exact=True).click()
            second = history.get_by_role("button", name=second_label, exact=True)
            expect(second).to_have_attribute("aria-current", "true")
            expect(message).to_have_value("")
            first.click()
            expect(message).to_have_value(initial)
            second.click()
            expect(message).to_have_value("")
            commands = page.evaluate("window.__fixtureChatCalls.map(c=>c.cmd)")
            assert [cmd for cmd in commands if cmd in {"local_chat_new", "local_chat_temporary_new"}] == [
                first_command, first_command, second_command,
            ]
            assert set(commands) <= {"local_chat_model_selected", "local_chat_new", "local_chat_temporary_new"}
            assert page.evaluate("window.__fixtureStream.turns(1)") == 0
            assert page.evaluate("window.__fixtureStream.turns(2**52)") == 0
            checks.append("initial-unowned-draft-temporary-new" if temporary else "initial-unowned-draft-ordinary-new")

            if not temporary:
                control = page.locator(".workspace-nav .nav-collapse-control")
                sidebar = page.locator(".workspace-nav")
                expect(control).to_be_visible()
                expect(control).to_have_attribute("aria-expanded", "true")
                control.click()
                expect(control).to_have_attribute("aria-expanded", "false")
                page.set_viewport_size({"width":900,"height":800})
                expect(control).not_to_be_visible()
                expect(page.get_by_role("button",name="Expand navigation",exact=True)).to_have_count(0)
                assert sidebar.bounding_box()["width"] == 64
                page.set_viewport_size({"width":WIDE[0],"height":WIDE[1]})
                expect(control).to_be_visible()
                expect(control).to_have_attribute("aria-expanded","false")
                control.click()
                expect(control).to_have_attribute("aria-expanded","true")
                assert sidebar.bounding_box()["width"] == 208
                page.set_viewport_size({"width":900,"height":800})
                expect(control).not_to_be_visible()
                expect(page.get_by_role("button",name="Collapse navigation",exact=True)).to_have_count(0)
                assert sidebar.bounding_box()["width"] == 64
                page.set_viewport_size({"width":WIDE[0],"height":WIDE[1]})
                expect(control).to_be_visible()
                expect(control).to_have_attribute("aria-expanded","true")
                checks.append("forced-compact-sidebar-control-truth")
                # The second selection is temporary. Both real notice elements use the warning token.
                for appearance in ("Dark","Light"):
                    theme(page, appearance)
                    notice=page.get_by_text("SilentExec does not save temporary sessions to its chat history.",exact=False)
                    require_computed_contrast(notice,"--warning",4.5,"temporary-notice-"+appearance.lower())
                    require_computed_contrast(page.get_by_text("Temporary · no chat-history save",exact=True),"--warning",4.5,"temporary-footer-"+appearance.lower())
            calls += page.evaluate("window.__fixtureCalls")
        finally:
            context.close()

    # An unavailable initial list must not orphan or silently transfer the
    # unowned draft when the authoritative history later becomes available.
    # Exercise both explicit creation modes after wide and compact navigation.
    for temporary in (False, True):
        context, page = open_page(fail_history=True)
        try:
            message = page.get_by_role("textbox", name="Message", exact=True)
            history = page.locator(".chat-history-list")
            reload_history = page.get_by_role("button", name="Reload history", exact=True)
            expect(reload_history).to_be_visible()
            expect(history.get_by_role("button")).to_have_count(0)
            initial = "  Recovered unowned draft\nsecond line  "
            message.fill(initial)
            reload_history.click()
            expect(reload_history).to_have_count(0)
            unsaved = history.get_by_role("button", name="New conversation draft", exact=True)
            expect(unsaved).to_have_attribute("aria-current", "true")
            expect(message).to_have_value(initial)
            first = history.get_by_role("button", name="Project discussion", exact=True)
            second = history.get_by_role("button", name="مراجعة المشروع", exact=True)
            first.click()
            expect(message).to_have_value("")
            message.fill("Independent saved-session draft")
            second.click()
            expect(message).to_have_value("")
            unsaved.click()
            expect(message).to_have_value(initial)
            page.set_viewport_size({"width":NARROW[0],"height":NARROW[1]})
            compact = page.get_by_role("combobox", name="Local conversations", exact=True)
            expect(compact).to_be_visible()
            expect(compact).to_have_value("")
            compact.select_option("1")
            expect(message).to_have_value("Independent saved-session draft")
            compact.select_option("2")
            expect(message).to_have_value("")
            compact.select_option("")
            expect(message).to_have_value(initial)
            assert page.evaluate("window.__fixtureCalls.filter(c=>c==='local_chat_list').length") == 2
            assert set(page.evaluate("window.__fixtureChatCalls.map(c=>c.cmd)")) <= {"local_chat_model_selected"}
            assert page.evaluate("window.__fixtureStream.turns(1)") == 2
            assert page.evaluate("window.__fixtureStream.turns(2)") == 2
            page.set_viewport_size({"width":WIDE[0],"height":WIDE[1]})
            start_label = "Temporary file chat" if temporary else "New conversation"
            command = "local_chat_temporary_new" if temporary else "local_chat_new"
            page.get_by_role("button", name=start_label, exact=True).click()
            expected_label = "[Temporary] Untitled conversation" if temporary else "Untitled conversation"
            created = history.get_by_role("button", name=expected_label, exact=True)
            expect(created).to_have_attribute("aria-current", "true")
            expect(unsaved).to_have_count(0)
            expect(message).to_have_value(initial)
            first.click()
            expect(message).to_have_value("Independent saved-session draft")
            second.click()
            expect(message).to_have_value("")
            created.click()
            expect(message).to_have_value(initial)
            commands = page.evaluate("window.__fixtureChatCalls.map(c=>c.cmd)")
            assert [cmd for cmd in commands if cmd != "local_chat_model_selected"] == [command]
            assert page.evaluate("window.__fixtureStream.turns(2**52)" if temporary else "window.__fixtureStream.turns(3)") == 0
            checks.append("history-reload-unowned-draft-temporary" if temporary else "history-reload-unowned-draft-ordinary")
            calls += page.evaluate("window.__fixtureCalls")
        finally:
            context.close()

    context,page = open_page(fail_history=True)
    try:
        warning=page.get_by_role("status").filter(has_text="Local history is not fully loaded.")
        reload_history=page.get_by_role("button",name="Reload history",exact=True)
        for appearance in ("Dark","Light"):
            theme(page, appearance)
            require_computed_contrast(warning,"--warning",4.5,"history-warning-"+appearance.lower())
            require_computed_contrast(reload_history,"--warning",4.5,"reload-history-"+appearance.lower())
        checks.append("warning-text-contrast-light-dark")

        # Use a durable fake stream to render the actual enabled Stop icon.
        page.get_by_role("button",name="New conversation",exact=True).click()
        message=page.get_by_role("textbox",name="Message",exact=True)
        expect(message).to_be_enabled()
        expect(page.get_by_role("checkbox")).to_be_enabled()
        page.get_by_role("checkbox").check()
        message.fill("Synthetic contrast request")
        page.evaluate("window.__fixtureStream.mode='holdPreview'")
        page.get_by_role("button",name="Send",exact=True).click()
        page.wait_for_function("!!window.__fixtureStream.startResume")
        stop=page.get_by_role("button",name="Stop",exact=True)
        for appearance in ("Light","Dark"):
            theme(page, appearance)
            expect(stop).to_be_enabled()
            icon=stop.locator("svg")
            expect(icon).to_have_count(1)
            require_computed_contrast(icon,"--danger",3.0,"stop-icon-"+appearance.lower(),property_name="stroke")
        stop.click()
        expect(page.get_by_role("button",name="Send",exact=True)).to_be_visible()
        expect(message).to_have_value("Synthetic contrast request")
        assert page.evaluate("window.__fixtureStream.currentTicket()") is None
        assert page.evaluate("window.__fixtureStream.turns(3)") == 0
        assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_cancel').length") == 1
        checks.append("enabled-stop-icon-contrast-light-dark")
        calls += page.evaluate("window.__fixtureCalls")
    finally:
        context.close()
    assert len(checks)==7 and len(set(checks))==7
    return checks,calls


def run(output):
    dist = Path(__file__).resolve().parents[1] / "dist"
    assert (dist / "index.html").is_file(), "Build desktop UI first"
    output.mkdir(parents=True, exist_ok=False)
    server = ThreadingHTTPServer(
        ("127.0.0.1", 0), partial(SimpleHTTPRequestHandler, directory=dist)
    )
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    url = f"http://127.0.0.1:{server.server_address[1]}"
    origin = urlsplit(url)
    denied_requests = []
    errors = []
    checks = []

    def http_route(route):
        destination = urlsplit(route.request.url)
        if (destination.scheme, destination.netloc) == (origin.scheme, origin.netloc):
            route.continue_()
        else:
            denied_requests.append("HTTP")
            route.abort()

    def websocket_route(route):
        denied_requests.append("WebSocket")
        route.close()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(
                headless=True, args=["--disable-background-networking"]
            )
            assert browser.version == EXPECTED_BROWSER, "Unexpected browser version"
            try:
                context = browser.new_context(
                    viewport={"width": WIDE[0], "height": WIDE[1]},
                    color_scheme="dark",
                    device_scale_factor=1,
                    service_workers="block",
                    locale="en-US",
                    timezone_id="UTC",
                )
                context.add_init_script(MOCK)
                context.route("**/*", http_route)
                context.route_web_socket("**/*", websocket_route)
                page = context.new_page()
                # Playwright 1.62 supports Clock (since 1.45). Install before
                # navigation; only the synthetic lost-response wait is advanced.
                page.clock.install()
                page.on("pageerror", lambda error: errors.append(str(error)))

                def shot(name):
                    assert name in EXPECTED_SCREENSHOTS
                    page.screenshot(path=str(output / name), animations="disabled", caret="hide")

                def nav(label):
                    page.get_by_role("navigation", name="Workspaces").get_by_role(
                        "button", name=label, exact=True
                    ).click()

                page.goto(url, wait_until="domcontentloaded")
                expect(page.get_by_role("heading", name="Chat", exact=True)).to_be_visible()

                page.get_by_role("button", name="Project discussion", exact=True).click()
                page.get_by_role("textbox", name="Message", exact=True).fill("Draft A")
                page.get_by_role("button", name="مراجعة المشروع", exact=True).click()
                expect(page.get_by_role("textbox", name="Message", exact=True)).to_have_value("")
                page.get_by_role("button", name="Project discussion", exact=True).click()
                expect(page.get_by_role("textbox", name="Message", exact=True)).to_have_value("Draft A")
                expect(page.get_by_role("button", name="Send", exact=True)).to_be_disabled()
                checks.append("chat-draft-isolation")
                shot("chat-dark-en.png")

                nav("Agent")
                expect(page.get_by_role("heading", name="Describe a task", exact=True)).to_be_visible()
                page.get_by_role("button", name="Open Calculator", exact=True).click()
                expect(page.get_by_role("textbox", name="Task goal")).to_have_value("Open Calculator")
                checks.append("agent-example-prefill-no-dispatch")
                shot("agent-dark-en.png")

                expect(page.locator("#agent-history-select")).to_be_disabled()
                expect(page.get_by_text("Agent history is not enabled in this build", exact=True)).to_be_visible()
                expect(page.get_by_text("History is held pending Agent qualification. Existing files are unchanged.", exact=True)).to_be_visible()
                checks.append("agent-history-held-no-ipc")
                new_task = page.get_by_role("button", name="New task", exact=True)
                page.once("dialog", lambda dialog: dialog.dismiss())
                new_task.click()
                expect(page.get_by_role("textbox", name="Task goal")).to_have_value("Open Calculator")
                shot("agent-held-draft-dark-en.png")
                page.once("dialog", lambda dialog: dialog.accept())
                new_task.click()
                expect(page.get_by_role("textbox", name="Task goal")).to_have_value("")
                expect(page.locator("#agent-history-select")).to_be_disabled()
                assert page.evaluate("window.__fixtureCalls.filter(c=>['run_agent_task','approve_tool_call','cancel_agent_task','list_agent_history'].includes(c)).length")==0
                checks.append("agent-new-task-draft-cancel-and-confirm")

                nav("Models")
                assert page.evaluate("window.__fixtureCalls.filter(c=>c==='local_chat_model_discover'||c==='local_chat_model_test').length")==0
                assert page.evaluate("window.__fixtureStream.savedEndpoint()")=="https://legacy-agent.invalid"
                expect(page.get_by_text("fixture-local:4b", exact=True)).to_have_count(0)
                page.get_by_role("button", name="Refresh list", exact=True).click()
                expect(page.get_by_text("fixture-local:4b", exact=True)).to_be_visible()
                page.wait_for_function("!!window.__fixtureStream.selectionResume")
                page.get_by_role("heading",name="Discovered models",exact=False).locator("xpath=../..").get_by_text("fixture-local:4b",exact=True).locator("xpath=../../..").get_by_role("button",name="Select",exact=True).click()
                page.wait_for_function("window.__fixtureStream.savedChatModel()==='fixture-local:4b'")
                expect(page.get_by_role("button",name="Selected",exact=True)).to_be_visible()
                page.evaluate("window.__fixtureStream.release('selectionResume')")
                # An old startup selection response must not replace the
                # acknowledged tag, even after its IPC finally resolves.
                page.wait_for_function("window.__fixtureStream.selectionReturned")
                expect(page.get_by_role("heading",name="Discovered models",exact=False).locator("xpath=../..").get_by_text("fixture-local:4b",exact=True).locator("xpath=../../..").get_by_role("button",name="Selected",exact=True)).to_be_visible()
                expect(page.locator("main").get_by_text("Selected chat model",exact=True).locator("xpath=..").get_by_text("fixture-local:4b",exact=True)).to_be_visible()
                expect(page.get_by_role("button",name="Test",exact=True)).to_be_enabled()
                assert page.evaluate("window.__fixtureStream.savedAgentModel()")=="fixture-local:2b"
                assert page.evaluate("window.__fixtureStream.savedEndpoint()")=="https://legacy-agent.invalid"
                page.evaluate("window.__fixtureStream.mismatchedTestOnce=true")
                page.get_by_role("button",name="Test",exact=True).click()
                expect(page.get_by_text("Local Chat test was not confirmed.",exact=False)).to_be_visible()
                expect(page.get_by_text("Synthetic local Chat receipt.",exact=False)).to_have_count(0)
                page.get_by_role("button",name="Test",exact=True).click()
                expect(page.get_by_text("Synthetic local Chat receipt.",exact=False)).to_be_visible()
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_model_test').map(c=>c.args.expectedModel)")==["fixture-local:4b","fixture-local:4b"]
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_model_test').map(c=>c.args.requestId)")==[1,2]
                page.get_by_role("button",name="Select",exact=True).click()
                page.wait_for_function("window.__fixtureStream.savedChatModel()==='fixture-local:2b'")
                expect(page.get_by_role("button",name="Refresh list",exact=True)).to_be_enabled()
                expect(page.get_by_text("Ultra-Fast", exact=True)).to_have_count(0)
                checks.append("model-discovery-fixture")
                shot("models-dark-en.png")

                nav("Tools")
                expect(page.get_by_text("Existing tool configuration is preserved; no tools are loaded in this Chat-only build.", exact=True)).to_be_visible()
                expect(page.get_by_role("button", name="Startup held", exact=True)).to_be_disabled()
                expect(page.get_by_text("synthetic-hidden-arg", exact=False)).to_have_count(0)
                assert page.evaluate("window.__fixtureCalls.filter(c=>['list_mcp_servers','save_mcp_server','delete_mcp_server','test_mcp_server','toggle_mcp_server','restart_mcp_server','list_available_tools','toggle_lan_bridge'].includes(c)).length")==0
                checks.append("held-tool-start")
                shot("tools-dark-en.png")

                nav("Settings")
                page.get_by_role("button", name="Light", exact=True).click()
                expect(page.locator("html")).to_have_attribute("data-theme", "light")
                checks.append("appearance-light")
                shot("settings-light-en.png")
                expect(page.get_by_text("On startup, an explicitly saved Agent model may seed the Chat model selection", exact=False)).to_be_visible()

                nav("Chat")
                expect(page.get_by_role("textbox", name="Message", exact=True)).to_have_value("Draft A")
                shot("chat-light-en.png")

                nav("Settings")
                page.get_by_role("button", name="العربية", exact=True).click()
                expect(page.locator("html")).to_have_attribute("dir", "rtl")
                shot("settings-light-ar.png")
                expect(page.get_by_text("عند بدء التطبيق قد يستخدم نموذج الوكيل المحفوظ صراحةً كتلميح لاختيار نموذج الدردشة", exact=False)).to_be_visible()
                checks.append("agent-model-startup-hint-disclosed-bilingually")
                page.get_by_role("navigation", name="مساحات العمل").get_by_role(
                    "button", name="الدردشة", exact=True
                ).click()
                page.set_viewport_size({"width": NARROW[0], "height": NARROW[1]})
                narrow_message = page.get_by_role("textbox", name="رسالة", exact=True)
                expect(narrow_message).to_be_visible()
                history = page.get_by_role("combobox", name="سجل المحادثات المحلية", exact=True)
                expect(history).to_be_visible()
                box = history.bounding_box()
                assert box and box["x"] >= 0 and box["x"] + box["width"] <= NARROW[0] and box["y"] >= 0 and box["y"] + box["height"] <= NARROW[1]
                history.select_option("2")
                expect(narrow_message).to_have_value("")
                history.select_option("1")
                expect(narrow_message).to_have_value("Draft A")
                assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")
                checks.append("rtl-narrow-history-selection-draft-isolation")
                shot("chat-narrow-light-ar.png")

                # Temporary evidence uses synthetic in-memory IPC only. Use four long
                # UTF-8-safe basenames, actual HTML file picker and a short RTL viewport.
                expect(page.get_by_text("لا يحفظ SilentExec المحادثة المؤقتة في سجل الدردشة.", exact=False)).to_be_visible()
                page.get_by_role("checkbox").check()  # Ordinary chat trust is not file trust.
                page.get_by_role("button", name="محادثة ملفات مؤقتة", exact=True).click()
                expect(narrow_message).to_have_value("")
                expect(page.get_by_role("checkbox")).not_to_be_checked()
                picker = page.locator("input[type=file]")
                picker.set_input_files({"name":"invalid.pdf", "mimeType":"application/pdf", "buffer":b"%PDF-fixture"})
                expect(page.get_by_role("alert")).to_contain_text("PDF")
                assert not any(c["cmd"] == "local_chat_attachment_add" for c in page.evaluate("window.__fixtureChatCalls"))
                names = [f"{i}-" + "ملف"*20 + "a"*24 + ".txt" for i in range(4)]
                assert all(len(name.encode()) <= 160 for name in names)
                for name in names:
                    picker.set_input_files({"name":name,"mimeType":"text/plain","buffer":b"synthetic-9021"})
                    expect(page.get_by_role("button",name=f"{name} (14 B)",exact=True)).to_have_count(1)
                first=page.get_by_role("button",name=f"{names[0]} (14 B)",exact=True)
                expect(first).to_have_attribute("aria-pressed","false")
                expect(page.get_by_text("synthetic-9021",exact=False)).to_have_count(0)
                first.click()
                page.get_by_role("checkbox").check()
                narrow_message.fill("سؤال اختباري")
                page.get_by_role("button",name="إرسال",exact=True).click()
                expect(page.get_by_role("alert")).to_contain_text("Synthetic failed generation")
                expect(narrow_message).to_have_value("سؤال اختباري")
                expect(first).to_have_attribute("aria-pressed","true")
                page.evaluate("window.__fixtureStream.mode='holdPreview'")
                page.get_by_role("button",name="إرسال",exact=True).click()
                page.wait_for_function("!!window.__fixtureStream.startResume")
                page.set_viewport_size({"width":ATTACHMENT_SHORT[0], "height":ATTACHMENT_SHORT[1]})
                ar_stop=page.get_by_role("button",name="إيقاف",exact=True)
                expect(ar_stop).to_be_enabled()
                for control in (narrow_message, ar_stop):
                    box=control.bounding_box()
                    assert box and box["x"] >= 0 and box["x"]+box["width"] <= ATTACHMENT_SHORT[0] and box["y"] >= 0 and box["y"]+box["height"] <= ATTACHMENT_SHORT[1], box
                assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")
                expect(page.get_by_text("Synthetic partial",exact=True)).to_have_count(1)
                checks.append("stream-rtl-short-stop-composer")
                page.evaluate("window.__fixtureStream.release('startResume')")
                page.evaluate("window.__fixtureStream.mode='normal'")
                page.set_viewport_size({"width":NARROW[0], "height":NARROW[1]})
                expect(page.get_by_text("Synthetic reply: synthetic-9021",exact=True)).to_be_visible()
                expect(first).to_have_attribute("aria-pressed","false")
                expect(narrow_message).to_have_value("")
                first.click()
                narrow_message.fill("متابعة")
                prior_lists=page.evaluate("window.__fixtureCalls.filter(c=>c==='local_chat_list').length")
                page.evaluate("window.__fixtureStream.mode='mismatchedAttachmentResult'")
                page.get_by_role("button",name="إرسال",exact=True).click()
                expect(page.get_by_text("Synthetic reply: synthetic-9021",exact=True)).to_have_count(2)
                expect(page.get_by_text("نص الملف المرسل في آخر طلب (بايت): 14/14",exact=True)).to_have_count(1)
                assert page.evaluate("window.__fixtureCalls.filter(c=>c==='local_chat_list').length")==prior_lists+1
                expect(first).to_have_attribute("aria-pressed","false")
                # Same question + same selected attachment + same byte
                # receipt, but an older DTO accompanies the new committed ticket.
                first.click()
                narrow_message.fill("متابعة")
                prior_lists=page.evaluate("window.__fixtureCalls.filter(c=>c==='local_chat_list').length")
                prior_reserves=page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reserve').length")
                page.evaluate("window.__fixtureStream.mode='staleAttachmentResult'")
                page.get_by_role("button",name="إرسال",exact=True).click()
                expect(page.get_by_text("Synthetic repeated reply: synthetic-9021",exact=True)).to_be_visible()
                expect(page.get_by_text("Synthetic reply: synthetic-9021",exact=True)).to_have_count(2)
                expect(narrow_message).to_have_value("")
                expect(first).to_have_attribute("aria-pressed","false")
                assert page.evaluate("window.__fixtureCalls.filter(c=>c==='local_chat_list').length")==prior_lists+1
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reserve').length")==prior_reserves+1
                page.evaluate("window.__fixtureStream.mode='normal'")
                # Four long filenames, receipt, warning, draft, short screen,
                # and RTL: composer/send must be fully inside the viewport.
                narrow_message.fill("مسودة مؤقتة لا تضيع")
                page.set_viewport_size({"width":ATTACHMENT_SHORT[0], "height":ATTACHMENT_SHORT[1]})
                panel=page.get_by_role("region",name="إعدادات الملفات والثقة")
                expect(panel).to_be_visible()
                assert panel.evaluate("(el) => el.scrollHeight > el.clientHeight"), "Panel must scroll"
                assert not panel.evaluate("(el) => el.scrollWidth > el.clientWidth + 1"), "Panel must not overflow horizontally"
                for control in (narrow_message,page.get_by_role("button",name="إرسال",exact=True)):
                    box=control.bounding_box()
                    assert box and box["x"] >= 0 and box["x"]+box["width"] <= ATTACHMENT_SHORT[0] and box["y"] >= 0 and box["y"]+box["height"] <= ATTACHMENT_SHORT[1], box
                assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")
                checks.append("temporary-four-long-filenames-rtl-short-composer")
                # Cancel must preserve both files and unsent draft, without IPC.
                prior=page.evaluate("window.__fixtureChatCalls.length")
                page.once("dialog",lambda dialog:dialog.dismiss())
                page.get_by_role("button",name="إغلاق المحادثة المؤقتة",exact=True).click()
                expect(narrow_message).to_have_value("مسودة مؤقتة لا تضيع")
                assert page.evaluate("window.__fixtureChatCalls.length")==prior
                # A durable session cannot see temporary attachment controls, and
                # normal draft remains exactly unchanged.
                tmp_value=history.input_value()
                history.select_option("1")
                expect(narrow_message).to_have_value("Draft A")
                expect(first).to_have_count(0)
                history.select_option(tmp_value)
                expect(narrow_message).to_have_value("مسودة مؤقتة لا تضيع")
                expect(first).to_have_count(1)
                first.click()
                page.get_by_role("button",name="إزالة "+names[0],exact=True).click()
                expect(first).to_have_count(0)
                expect(narrow_message).to_have_value("مسودة مؤقتة لا تضيع")
                expect(page.get_by_text("Synthetic reply: synthetic-9021",exact=True)).to_have_count(2)
                synthetic=page.evaluate("window.__fixtureChatCalls")
                sends=[c for c in synthetic if c["cmd"]=="local_chat_stream_reserve"]
                assert len(sends)==4 and all(c["args"]["attachment"]["session_id"]==int(tmp_value) for c in sends)
                assert all(c["args"]["attachment"]["attachment_id"]==1 for c in sends)
                assert not any(c["cmd"]=="local_chat_temporary_close" for c in synthetic)
                checks += ["temporary-explicit-selection-retry-followup", "temporary-cancel-remove-draft-isolation"]
                # An actual synthetic attached request hitting the length
                # limit must keep selected file and unsent draft (RTL).
                page.set_viewport_size({"width": NARROW[0], "height": NARROW[1]})
                second = page.get_by_role("button", name=names[1]+" (14 B)", exact=True)
                second.click()
                expect(second).to_have_attribute("aria-pressed", "true")
                before_limit_turns = page.evaluate("(id)=>window.__fixtureStream.turns(id)",int(tmp_value))
                page.evaluate("window.__fixtureStream.mode='lengthLimited'")
                page.get_by_role("button",name="إرسال",exact=True).click()
                expect(page.get_by_role("textbox",name="نص المعاينة غير المحفوظة",exact=True)).to_have_value("Synthetic partial capped")
                expect(second).to_have_attribute("aria-pressed", "true")
                expect(narrow_message).to_have_value("مسودة مؤقتة لا تضيع")
                assert page.evaluate("(id)=>window.__fixtureStream.turns(id)",int(tmp_value))==before_limit_turns
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reserve').at(-1).args.attachment.attachment_id")==2
                expect(page.get_by_role("button",name="أرشفة المحادثة",exact=True)).to_have_count(0)
                checks.append("length-limited-temporary-rtl-retains-selected-evidence")
                # Distinct stream lifecycle tests. The browser executes the actual
                # Tauri Channel wrapper against the fixture callback registry.
                # No real native process, renderer or network-model call.
                page.set_viewport_size({"width": WIDE[0], "height": WIDE[1]})
                page.get_by_role("navigation", name="مساحات العمل").get_by_role("button", name="الإعدادات", exact=True).click()
                page.get_by_role("button", name="English", exact=True).click()
                expect(page.locator("html")).to_have_attribute("dir", "ltr")
                nav("Chat")
                page.get_by_role("button", name="Project discussion", exact=True).click()
                message = page.get_by_role("textbox", name="Message", exact=True)
                page.get_by_role("checkbox").check()
                stop = page.get_by_role("button", name="Stop", exact=True)
                send = page.get_by_role("button", name="Send", exact=True)
                mode = lambda value: page.evaluate("(v) => {window.__fixtureStream.mode=v;}", value)
                wait_gate = lambda key: page.wait_for_function("(k) => !!window.__fixtureStream[k]", arg=key)
                release = lambda key: page.evaluate("(k) => window.__fixtureStream.release(k)", key)
                # A cooperating instance appends the identical question
                # between the renderer's last read and native reservation.
                # Native rejects before ticket/start; authoritative reload
                # preserves the draft and never retries Send automatically.
                initial_turns=page.evaluate("window.__fixtureStream.turns(1)")
                stale_reserves=page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reserve').length")
                stale_starts=page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_start').length")
                stale_lists=page.evaluate("window.__fixtureCalls.filter(c=>c==='local_chat_list').length")
                mode("externalAppendBeforeReserve")
                message.fill("Repeated external question")
                send.click()
                expect(page.get_by_role("alert")).to_contain_text("Conversation history changed and was reloaded.")
                expect(page.get_by_text("Intervening external reply",exact=True)).to_be_visible()
                expect(message).to_have_value("Repeated external question")
                expect(send).to_be_enabled()
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reserve').length")==stale_reserves+1
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_start').length")==stale_starts
                assert page.evaluate("window.__fixtureCalls.filter(c=>c==='local_chat_list').length")==stale_lists+1
                assert page.evaluate("window.__fixtureStream.turns(1)")==initial_turns+2
                assert page.evaluate("window.__fixtureStream.currentTicket()") is None
                # Explicit Send after review is distinct from the already
                # recorded external identical question, and is dispatched once.
                mode("staleReviewedSend")
                send.click()
                expect(message).to_have_value("")
                expect(send).to_be_disabled()
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reserve').length")==stale_reserves+2
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_start').length")==stale_starts+1
                assert page.evaluate("window.__fixtureStream.turns(1)")==initial_turns+4
                expect(page.get_by_text("Repeated external question",exact=True)).to_have_count(2)
                expect(page.get_by_text("Synthetic reply to reviewed history",exact=True)).to_be_visible()
                checks.append("stale-renderer-baseline-reloads-before-explicit-resend")
                # An authoritative reload can itself fail. Even keyboard
                # submission must not re-reserve until explicit successful reload.
                failure_reserves=page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reserve').length")
                failure_starts=page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_start').length")
                failure_turns=page.evaluate("window.__fixtureStream.turns(1)")
                mode("externalAppendBeforeReserveReloadFail")
                message.fill("Keep draft until explicit reload")
                send.click()
                expect(page.get_by_role("alert")).to_contain_text("Conversation history changed; no request started. Reload history before sending.")
                expect(message).to_have_value("Keep draft until explicit reload")
                expect(send).to_be_disabled()
                message.press("Enter")
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reserve').length")==failure_reserves+1
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_start').length")==failure_starts
                assert page.evaluate("window.__fixtureStream.turns(1)")==failure_turns+2
                expect(page.get_by_text("External reply after failed reload",exact=True)).to_have_count(0)
                page.get_by_role("button",name="Reload history",exact=True).click()
                expect(page.get_by_text("External reply after failed reload",exact=True)).to_be_visible()
                expect(message).to_have_value("Keep draft until explicit reload")
                expect(send).to_be_enabled()
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reserve').length")==failure_reserves+1
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_start').length")==failure_starts
                mode("staleReloadReviewedSend")
                send.click()
                expect(message).to_have_value("")
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reserve').length")==failure_reserves+2
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_start').length")==failure_starts+1
                assert page.evaluate("window.__fixtureStream.turns(1)")==failure_turns+4
                expect(page.get_by_text("Synthetic reply after explicit reload",exact=True)).to_be_visible()
                checks.append("stale-reload-failure-blocks-send-until-authoritative-reload")
                committed_turns = page.evaluate("window.__fixtureStream.turns(1)")

                mode("holdReserve")
                starts_before=sum(c["cmd"]=="local_chat_stream_start" for c in page.evaluate("window.__fixtureChatCalls"))
                message.fill("Stop while reserving")
                send.click()
                wait_gate("reserveResume")
                expect(stop).to_be_enabled()
                stop.click()
                release("reserveResume")
                expect(page.get_by_text("Local request cancellation confirmed", exact=False)).to_be_visible()
                expect(message).to_have_value("Stop while reserving")
                assert sum(c["cmd"]=="local_chat_stream_start" for c in page.evaluate("window.__fixtureChatCalls"))==starts_before
                assert page.evaluate("window.__fixtureStream.turns(1)")==committed_turns

                mode("holdMetadata")
                message.fill("Stop during stalled metadata")
                message.press("Enter")
                wait_gate("startResume")
                expect(stop).to_be_enabled()
                # Keyboard activation uses the same native button click and
                # must not become a Send when cancellation unlocks the draft.
                stop.focus()
                expect(stop).to_be_focused()
                stop.press("Space")
                expect(page.get_by_text("Stop requested; awaiting confirmation", exact=False)).to_be_visible()
                check_button=page.get_by_role("button",name="Check request",exact=True)
                expect(check_button).to_be_enabled()
                prior_reconcile=page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reconcile').length")
                check_button.click()
                page.wait_for_function("(n) => window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reconcile').length>n", arg=prior_reconcile)
                expect(check_button).to_be_enabled()
                expect(page.get_by_text("Stop requested; awaiting confirmation", exact=False)).to_be_visible()
                expect(page.get_by_text("Outcome uncertain",exact=False)).to_have_count(0)
                release("startResume")
                expect(page.get_by_text("Local request cancellation confirmed", exact=False)).to_be_visible()
                expect(message).to_have_value("Stop during stalled metadata")
                assert page.evaluate("window.__fixtureStream.turns(1)")==committed_turns
                checks.append("stream-stop-before-start-and-stalled-metadata")

                mode("holdPreview")
                message.fill("Preview then navigate")
                send.click()
                wait_gate("startResume")
                expect(page.get_by_text("Synthetic partial", exact=True)).to_be_visible()
                assert page.evaluate("window.__fixtureStream.turns(1)")==committed_turns
                nav("Models")
                nav("Chat")
                expect(stop).to_be_visible()
                expect(page.get_by_text("Synthetic partial", exact=True)).to_be_visible()
                expect(page.get_by_role("button",name="Check request",exact=True)).to_have_count(0)
                page.evaluate("window.__fixtureStream.advancePreview()")
                expect(page.get_by_text("Synthetic partial more", exact=True)).to_be_visible()
                expect(page.get_by_role("button",name="Check request",exact=True)).to_have_count(0)
                release("startResume")
                expect(message).to_have_value("")
                expect(send).to_be_disabled()
                expect(page.get_by_text("Synthetic partial more", exact=False)).to_have_count(0)
                expect(page.get_by_text("Synthetic partial", exact=False)).to_have_count(0)
                expect(page.get_by_text("No directly selected file", exact=True)).to_be_visible()
                committed_turns += 2
                assert page.evaluate("window.__fixtureStream.turns(1)")==committed_turns
                checks.append("stream-provisional-preview-navigation-authoritative-result")

                mode("lostError")
                message.fill("Commit then IPC error")
                send.click()
                expect(message).to_have_value("")
                assert page.evaluate("window.__fixtureStream.turns(1)")==committed_turns+2
                committed_turns += 2
                mode("lostResult")
                message.fill("Commit with lost start response")
                send.click()
                wait_gate("lostResultResume")
                lost_ticket=page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_start').at(-1).args.ticket")
                expect(page.get_by_role("button",name="Check request",exact=True)).to_have_count(0)
                # Only the renderer's bounded lost-response watchdog opens
                # recovery; never poll while the healthy preview is active.
                before_watchdog=page.evaluate("window.__fixtureChatCalls.length")
                page.clock.fast_forward(136_000)
                expect(page.get_by_text("Outcome uncertain",exact=False)).to_be_visible()
                assert page.evaluate("window.__fixtureChatCalls.length")==before_watchdog
                page.get_by_role("button",name="Check request",exact=True).click()
                expect(message).to_have_value("")
                assert page.evaluate("window.__fixtureStream.turns(1)")==committed_turns+2
                committed_turns += 2
                mode("holdPreview")
                message.fill("Later independent draft")
                send.click()
                wait_gate("startResume")
                later_ticket=page.evaluate("window.__fixtureStream.currentTicket()")
                assert later_ticket and later_ticket!=lost_ticket and later_ticket["session_id"]==1
                release("lostResultResume")
                # Prove the held old response actually returns while the
                # newer native/mock start remains gated; don't race its
                # async completion with a pointer action on a moving view.
                page.wait_for_function("(t) => window.__fixtureStream.lostReturned?.session_id===t.session_id && window.__fixtureStream.lostReturned?.request_id===t.request_id", arg=lost_ticket)
                page.evaluate("window.__fixtureStream.late()")
                assert page.evaluate("window.__fixtureStream.lateDelivered")==lost_ticket
                # Drive bounded browser frames after the queued old callback.
                # This is deterministic synthetic clock advancement, not a
                # real sleep or an inference/transport timing assertion.
                page.clock.run_for(64)
                expect(message).to_have_value("Later independent draft")
                expect(page.get_by_text("Synthetic partial", exact=True)).to_be_visible()
                expect(page.get_by_text("STALE_NATIVE_PREVIEW", exact=False)).to_have_count(0)
                assert page.evaluate("window.__fixtureStream.currentTicket()")==later_ticket
                # Fresh actionability and real pointer hit test. Keep original
                # cancellation assertion and diagnose exact IPC on failure.
                current_stop=page.get_by_role("button",name="Stop",exact=True)
                expect(current_stop).to_be_visible()
                expect(current_stop).to_be_enabled()
                current_stop.scroll_into_view_if_needed()
                hit=current_stop.evaluate("(el) => {const r=el.getBoundingClientRect(); const target=document.elementFromPoint(r.left+r.width/2,r.top+r.height/2); return !!target && el.contains(target);}")
                prior_reserves=page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reserve').length")
                prior_starts=page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_start').length")
                prior_submits=page.evaluate("window.__fixtureStream.submitCount")
                current_stop.evaluate("(el) => {window.__fixtureStopNode=el;}")
                try:
                    assert hit, "Stop center is not a pointer-hit target"
                    current_stop.click()
                    page.wait_for_function("(t) => window.__fixtureChatCalls.some(c=>c.cmd==='local_chat_stream_cancel' && c.args.ticket.session_id===t.session_id && c.args.ticket.request_id===t.request_id)",arg=later_ticket,timeout=5000)
                    expect(page.get_by_text("Local request cancellation confirmed", exact=False)).to_be_visible()
                    expect(send).to_be_enabled()
                    # The canceled Stop node must be detached, not converted
                    # into the Send submitter by React reconciliation.
                    assert send.evaluate("(el) => el!==window.__fixtureStopNode && !window.__fixtureStopNode.isConnected")
                    page.evaluate("delete window.__fixtureStopNode")
                    # Let the real click/default action and scheduled frames
                    # settle; cancellation alone must issue no new inference.
                    page.clock.run_for(64)
                    assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reserve').length")==prior_reserves
                    assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_start').length")==prior_starts
                    assert page.evaluate("window.__fixtureStream.currentTicket()") is None
                    assert page.evaluate("window.__fixtureStream.submitCount")==prior_submits
                    # A submit without the actual Send submitter is rejected,
                    # even with the preserved draft and model trust enabled.
                    message.evaluate("(el) => el.form.requestSubmit()")
                    page.clock.run_for(64)
                    assert page.evaluate("window.__fixtureStream.submitCount")==prior_submits+1
                    assert not page.evaluate("window.__fixtureStream.submits.at(-1).hasSubmitter")
                    assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reserve').length")==prior_reserves
                    assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_start').length")==prior_starts
                    expect(message).to_have_value("Later independent draft")
                except Exception as error:
                    trace=page.evaluate("""() => ({
                        state:window.__fixtureStream.state(),
                        clicks:window.__fixtureStream.buttonClicks,
                        submits:window.__fixtureStream.submits,
                        cancels:window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_cancel').map(c=>c.args.ticket),
                        reserveCount:window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reserve').length,
                        startCount:window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_start').length,
                        status:Array.from(document.querySelectorAll('main [role=status]'),el=>el.textContent)
                    })""")
                    raise AssertionError(f"Later exact Stop failure, expected={later_ticket}, hit={hit}, trace={trace}") from error
                assert page.evaluate("(t)=>window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_cancel'&&c.args.ticket.session_id===t.session_id&&c.args.ticket.request_id===t.request_id).length",later_ticket)==1
                expect(message).to_have_value("Later independent draft")
                assert page.evaluate("window.__fixtureStream.turns(1)")==committed_turns
                checks += ["stream-lost-result-receipt-reload-stale-response-isolation", "stream-stop-distinct-submit-control-no-implicit-retry"]

                # The exact saved ticket can commit before the start response
                # is lost and a cooperating second instance append a later pair.
                # Reconcile the original position, keep the entire later history,
                # and never infer/reserve a second time.
                def receipt_counts():
                    return page.evaluate("""() => ({
                        reserves:window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_reserve').length,
                        starts:window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_stream_start').length,
                        lists:window.__fixtureCalls.filter(c=>c==='local_chat_list').length
                    })""")
                first_counts=receipt_counts()
                mode("lostErrorExternalAppend")
                message.fill("Committed before another instance")
                send.click()
                expect(message).to_have_value("")
                expect(send).to_be_disabled()
                expect(page.get_by_text("Committed before another instance",exact=True)).to_be_visible()
                expect(page.get_by_text("Original committed reply: Committed before another instance",exact=True)).to_be_visible()
                expect(page.get_by_text("External later question",exact=True)).to_be_visible()
                expect(page.get_by_text("External later reply: Committed before another instance",exact=True)).to_be_visible()
                expect(page.get_by_text("Outcome uncertain",exact=False)).to_have_count(0)
                assert receipt_counts()=={"reserves":first_counts["reserves"]+1,
                    "starts":first_counts["starts"]+1,"lists":first_counts["lists"]+1}
                assert page.evaluate("window.__fixtureStream.turns(1)")==committed_turns+4
                committed_turns+=4
                assert page.evaluate("window.__fixtureStream.currentTicket()") is None
                checks.append("committed-saved-receipt-recovers-original-offset-and-full-later-history")

                # Changed prefix, changed committed user at the original
                # offset, and malformed later suffixes must remain uncertain.
                # The later pair repeats the same question; neither scanning
                # nor truncating the suffix can settle the request. Only an
                # explicit check against the restored authoritative DTO does.
                for failure_mode,draft in [
                    ("lostErrorExternalAppendPrefixMismatch","Prefix mismatch committed question"),
                    ("lostErrorExternalAppendOffsetMismatch","Offset mismatch committed question"),
                    ("lostErrorExternalAppendOddSuffix","Odd suffix committed question"),
                    ("lostErrorExternalAppendBlankSuffix","Blank suffix committed question"),
                ]:
                    before=receipt_counts()
                    mode(failure_mode)
                    message.fill(draft)
                    send.click()
                    expect(page.get_by_role("alert")).to_contain_text("Commit was confirmed, but history could not be reloaded")
                    expect(page.get_by_text("Outcome uncertain",exact=False)).to_be_visible()
                    expect(message).to_have_value(draft)
                    expect(send).to_have_count(0)
                    expect(page.get_by_text("Original committed reply: "+draft,exact=True)).to_have_count(0)
                    expect(page.get_by_text("External later reply: "+draft,exact=True)).to_have_count(0)
                    assert receipt_counts()=={"reserves":before["reserves"]+1,
                        "starts":before["starts"]+1,"lists":before["lists"]+1}
                    assert page.evaluate("window.__fixtureStream.turns(1)")==committed_turns+4
                    assert page.evaluate("window.__fixtureStream.currentTicket()") is None
                    page.clock.run_for(64)
                    assert receipt_counts()=={"reserves":before["reserves"]+1,
                        "starts":before["starts"]+1,"lists":before["lists"]+1}
                    page.evaluate("window.__fixtureStream.receiptReloadMismatch=null")
                    page.get_by_role("button",name="Check request",exact=True).click()
                    expect(message).to_have_value("")
                    expect(page.get_by_text(draft,exact=True)).to_have_count(2)
                    expect(page.get_by_text("Original committed reply: "+draft,exact=True)).to_be_visible()
                    expect(page.get_by_text("External later reply: "+draft,exact=True)).to_be_visible()
                    expect(page.get_by_text("Outcome uncertain",exact=False)).to_have_count(0)
                    assert receipt_counts()=={"reserves":before["reserves"]+1,
                        "starts":before["starts"]+1,"lists":before["lists"]+2}
                    committed_turns+=4
                    assert page.evaluate("window.__fixtureStream.turns(1)")==committed_turns
                checks.append("committed-saved-receipt-refuses-prefix-original-offset-and-malformed-suffix")
                # Reload while temporary chat still exists in the mock. This resets
                # synthetic process-local data, not a real Tauri native process.
                old_calls=page.evaluate("window.__fixtureCalls")
                # Stream lifecycle checks above used WIDE; restore the
                # compact layout required by this original reload assertion.
                page.set_viewport_size({"width": NARROW[0], "height": NARROW[1]})
                assert page.evaluate("[window.innerWidth, window.innerHeight]")==list(NARROW)
                page.reload(wait_until="domcontentloaded")
                assert page.evaluate("[window.innerWidth, window.innerHeight]")==list(NARROW)
                expect(page.get_by_role("heading",name="Chat",exact=True)).to_be_visible()
                expect(page.get_by_role("combobox",name="Local conversations",exact=True)).to_have_value("2")
                expect(page.get_by_text("[Temporary]",exact=False)).to_have_count(0)
                expect(page.get_by_text("synthetic-9021",exact=False)).to_have_count(0)
                checks.append("synthetic-process-reset-temporary-not-in-durable-history")

                # The initial authoritative history list can fail without
                # losing saved conversations. Creating a new session must not
                # hide the retry; retry restores all sessions and keeps draft.
                old_calls += page.evaluate("window.__fixtureCalls")
                page.evaluate("sessionStorage.setItem('fixture-fail-initial-history','1')")
                page.reload(wait_until="domcontentloaded")
                reload_history = page.get_by_role("button", name="Reload history", exact=True)
                expect(reload_history).to_be_visible()
                expect(page.get_by_role("alert")).to_contain_text("Synthetic initial history read failed")
                page.get_by_role("button", name="New conversation", exact=True).click()
                history_after_failure = page.get_by_role("combobox", name="Local conversations", exact=True)
                expect(history_after_failure).to_have_value("3")
                expect(reload_history).to_be_enabled()
                expect(page.get_by_role("alert")).to_have_count(0)
                incomplete_draft = page.get_by_role("textbox", name="Message", exact=True)
                incomplete_draft.fill("Draft after incomplete history")
                reload_history.click()
                expect(reload_history).to_have_count(0)
                expect(history_after_failure).to_have_value("3")
                expect(incomplete_draft).to_have_value("Draft after incomplete history")
                assert set(history_after_failure.locator("option").evaluate_all("(els)=>els.map(e=>e.value)"))=={"1","2","3"}
                history_after_failure.select_option("1")
                expect(page.get_by_text("Explain the difference between local and remote inference.", exact=True)).to_be_visible()
                history_after_failure.select_option("3")
                expect(incomplete_draft).to_have_value("Draft after incomplete history")
                checks.append("history-reload-survives-creation-and-restores-complete-list")

                # Exact length receipt must retain provisional text and draft,
                # without adding a saved pair or blocking future explicit work.
                expect(page.get_by_role("button", name="Archive conversation", exact=True)).to_be_disabled()
                page.get_by_role("checkbox").check()
                page.evaluate("window.__fixtureStream.mode='lengthLimited'")
                page.get_by_role("button", name="Send", exact=True).click()
                expect(page.get_by_role("textbox", name="Unsaved preview text", exact=True)).to_have_value("Synthetic partial capped")
                expect(incomplete_draft).to_have_value("Draft after incomplete history")
                assert page.evaluate("window.__fixtureStream.turns(3)")==0
                assert page.evaluate("window.__fixtureStream.state().lastReceipt.outcome")=="length_limited"
                expect(page.get_by_text("Response limit reached;", exact=False)).to_be_visible()
                history_after_failure.select_option("1")
                expect(page.get_by_role("textbox", name="Unsaved preview text", exact=True)).to_have_count(0)
                history_after_failure.select_option("3")
                expect(page.get_by_role("textbox", name="Unsaved preview text", exact=True)).to_have_value("Synthetic partial capped")
                expect(incomplete_draft).to_have_value("Draft after incomplete history")
                # Reasoning can consume the entire prediction budget without
                # any visible text; cap receipt still truthful, no fake preview.
                page.evaluate("window.__fixtureStream.mode='emptyLengthLimited'")
                page.get_by_role("button", name="Send", exact=True).click()
                expect(page.get_by_text("Preview unavailable or incomplete.", exact=True)).to_be_visible()
                expect(page.get_by_role("textbox", name="Unsaved preview text", exact=True)).to_have_count(0)
                expect(incomplete_draft).to_have_value("Draft after incomplete history")
                assert page.evaluate("window.__fixtureStream.turns(3)")==0
                assert page.evaluate("window.__fixtureStream.state().lastReceipt.outcome")=="length_limited"
                incomplete_draft.fill("")
                archive = page.get_by_role("button", name="Archive conversation", exact=True)
                expect(archive).to_be_disabled()
                page.get_by_role("button", name="Dismiss unsaved preview", exact=True).click()
                expect(archive).to_be_enabled()
                checks.append("length-limited-receipt-retains-selectable-preview-and-draft-without-save")

                # Decline, failure, and explicit durable archive are distinct.
                page.once("dialog", lambda dialog: dialog.dismiss())
                archive.click()
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_archive').length")==0
                page.evaluate("window.__fixtureStream.failNextArchive=true")
                page.once("dialog", lambda dialog: dialog.accept())
                archive.click()
                expect(page.get_by_role("alert")).to_contain_text("Archive could not be confirmed")
                expect(history_after_failure).to_have_value("3")
                expect(archive).to_be_disabled()
                expect(reload_history).to_be_enabled()
                reload_history.click()
                expect(reload_history).to_have_count(0)
                expect(history_after_failure).to_have_value("3")
                expect(archive).to_be_enabled()
                # Archive an actual saved conversation; other histories remain.
                history_after_failure.select_option("1")
                page.once("dialog", lambda dialog: dialog.accept())
                archive.click()
                expect(page.get_by_text("Archived to a local JSON file:", exact=True)).to_be_visible()
                expect(page.get_by_text("fixture-conversation-1.json", exact=False)).to_be_visible()
                assert set(history_after_failure.locator("option").evaluate_all("(els)=>els.map(e=>e.value)"))=={"2","3"}
                assert page.evaluate("window.__fixtureStream.archives.map(a=>[a.id,a.messages.length])")==[[1,2]]
                assert page.evaluate("window.__fixtureChatCalls.filter(c=>c.cmd==='local_chat_archive').map(c=>c.args.sessionId)")==[3,1]
                checks.append("archive-confirmation-failure-reload-and-durable-history-isolation")

                # All config/Agent events remain mocked; starting an Agent
                # task would be rejected by the fixture allowlist. Test both
                # pending and failed settings saves as distinct admission gates.
                page.set_viewport_size({"width": WIDE[0], "height": WIDE[1]})
                nav("Agent")
                task_goal = page.get_by_role("textbox", name="Task goal", exact=True)
                task_goal.fill("Synthetic mode-change draft")
                start_task = page.get_by_role("button", name="Start task", exact=True)
                expect(start_task).to_be_disabled()
                expect(page.get_by_text("execution is held pending provider and action qualification.",exact=False)).to_be_visible()
                nav("Settings")
                page.evaluate("Object.assign(window.__fixtureStream,{holdNextConfig:true,failNextConfig:true})")
                page.get_by_role("button", name="Confirm", exact=True).click()
                page.wait_for_function("!!window.__fixtureStream.configResume")
                expect(page.get_by_role("button", name="Preview", exact=True)).to_have_attribute("aria-pressed", "true")
                expect(page.get_by_text("Saving execution mode: Confirm", exact=False)).to_be_visible()
                assert page.evaluate("window.__fixtureStream.savedMode()")=="dry_run"
                nav("Agent")
                expect(start_task).to_be_disabled()
                expect(task_goal).to_have_value("Synthetic mode-change draft")
                expect(page.get_by_text("Task start is held until confirmed", exact=False)).to_be_visible()
                task_goal.press("Enter")
                assert page.evaluate("window.__fixtureCalls.filter(c=>c==='run_agent_task').length")==0
                page.evaluate("window.__fixtureStream.release('configResume')")
                expect(page.get_by_text("Requested execution mode not confirmed", exact=False)).to_be_visible()
                expect(start_task).to_be_disabled()
                expect(task_goal).to_have_value("Synthetic mode-change draft")
                task_goal.press("Enter")
                assert page.evaluate("window.__fixtureCalls.filter(c=>c==='run_agent_task').length")==0
                nav("Settings")
                expect(page.get_by_text("Requested mode not confirmed: Confirm", exact=False)).to_be_visible()
                page.evaluate("window.__fixtureStream.holdNextConfig=true")
                page.get_by_role("button", name="Confirm", exact=True).click()
                page.wait_for_function("!!window.__fixtureStream.configResume")
                page.evaluate("window.__fixtureStream.release('configResume')")
                expect(page.get_by_role("button", name="Confirm", exact=True)).to_have_attribute("aria-pressed", "true")
                assert page.evaluate("window.__fixtureStream.savedMode()")=="interactive"
                nav("Agent")
                expect(start_task).to_be_disabled()
                expect(task_goal).to_have_value("Synthetic mode-change draft")
                assert page.evaluate("window.__fixtureCalls.filter(c=>c==='run_agent_task').length")==0
                checks.append("agent-mode-pending-failed-and-acknowledged-dispatch-held")

                # A newer endpoint draft must survive the older acknowledged
                # save and tab navigation. Both addresses are inert mock values.
                nav("Settings")
                endpoint = page.locator("#ollama-endpoint")
                save_endpoint = page.get_by_role("button", name="Save", exact=True)
                endpoint.fill("http://127.0.0.1:11435")
                page.evaluate("window.__fixtureStream.holdNextConfig=true")
                save_endpoint.click()
                page.wait_for_function("!!window.__fixtureStream.configResume")
                expect(save_endpoint).to_be_disabled()
                expect(endpoint).to_be_enabled()
                endpoint.fill("http://127.0.0.1:11436")
                nav("Agent")
                nav("Settings")
                expect(endpoint).to_have_value("http://127.0.0.1:11436")
                page.evaluate("window.__fixtureStream.release('configResume')")
                expect(save_endpoint).to_be_enabled()
                expect(endpoint).to_have_value("http://127.0.0.1:11436")
                assert page.evaluate("window.__fixtureStream.savedEndpoint()")=="http://127.0.0.1:11435"
                save_endpoint.click()
                expect(save_endpoint).to_be_disabled()
                expect(endpoint).to_have_value("http://127.0.0.1:11436")
                assert page.evaluate("window.__fixtureStream.savedEndpoint()")=="http://127.0.0.1:11436"
                checks.append("endpoint-draft-survives-pending-save-and-navigation")

                review_checks, review_calls = review_ui_regressions(browser, url, http_route, websocket_route, errors)
                checks += review_checks
                calls = old_calls + page.evaluate("window.__fixtureCalls") + review_calls
                # Every allowed mutation above is mock-only; reject any other IPC.
                assert set(calls) <= ALLOWED_CALLS, "Unexpected synthetic IPC command"
                assert set(("get_app_config", "local_chat_list",
                            "local_chat_model_selected", "local_chat_model_discover", "local_chat_model_select",
                            "local_chat_model_test", "save_app_config")) <= set(calls), "Fixture not exercised"
                context.close()
                assert not denied_requests, "External HTTP/WebSocket request attempted"
                assert not errors, "Browser page error"
                artifacts = verify_screenshots(output)
                result = {
                    "fixture_only": True,
                    "browser_version": browser.version,
                    "checks": checks,
                    "page_errors": 0,
                    "external_requests": 0,
                    "native_dispatch_calls": 0,
                    "screenshots": artifacts,
                }
                (output / "manifest.json").write_text(
                    json.dumps(result, indent=2) + "\n", encoding="utf-8"
                )
                print(json.dumps(result, ensure_ascii=False))
            finally:
                browser.close()
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--output-dir", required=True, type=Path)
    args = parser.parse_args()
    run(args.output_dir.resolve())
