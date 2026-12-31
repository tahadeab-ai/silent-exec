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
EXPECTED_SCREENSHOTS = {
    "chat-dark-en.png": WIDE,
    "agent-dark-en.png": WIDE,
    "agent-history-dark-en.png": WIDE,
    "models-dark-en.png": WIDE,
    "tools-dark-en.png": WIDE,
    "settings-light-en.png": WIDE,
    "chat-light-en.png": WIDE,
    "settings-light-ar.png": WIDE,
    "chat-narrow-light-ar.png": NARROW,
}

# Read-only fixture responses plus fake process-local preference updates.
ALLOWED_CALLS = {
    "get_app_config",
    "save_app_config",
    "check_system_health",
    "list_ollama_models",
    "local_chat_list",
    "list_agent_history",
    "list_available_tools",
    "plugin:event|listen",
    "plugin:event|unlisten",
}

MOCK = r"""
(() => {
 const defaults = {language:"en", mode:"dry_run", fast_router_enabled:true, disable_thinking:true, omniparser_url:"", disabled_tools:[], backend:"ollama", ollama_url:"http://127.0.0.1:11434", ollama_model:"fixture-local:2b", openai_api_key_saved:true, bridge_running:false};
 let config = {...defaults};
 const sessions = [
   {id:1,title:"Project discussion",messages:[{role:"user", content:"Explain the difference between local and remote inference."},{role:"assistant",content:"Local inference executes on your computer. Remote inference sends approved inputs to a provider. The interface must report which runtime it actually uses."}],last_omitted_pairs:0},
   {id:2,title:"مراجعة المشروع",messages:[{role:"user",content:"ما الذي يجب اختباره؟"},{role:"assistant",content:"اختبر الواجهة والسياق ومسار الاستدلال قبل نشر أي إصدار."}],last_omitted_pairs:1}
 ];
 const calls=[];
 window.__fixtureCalls=calls;
 window.__TAURI_INTERNALS__={
  transformCallback:()=>1, unregisterCallback:()=>{},
  invoke:async(cmd,args={})=>{
   calls.push(cmd);
   switch(cmd) {
    case "get_app_config": return config;
    case "save_app_config":
      for(const k of ["language","mode","backend"]) if(args[k]!==undefined) config[k]=args[k];
      if(args.ollamaModel!==undefined) config.ollama_model=args.ollamaModel;
      if(args.ollamaUrl!==undefined) config.ollama_url=args.ollamaUrl;
      return null;
    case "check_system_health": return {safe_mode:true,ollama_reachable:true,mcp_servers:[{name:"windows-mcp",enabled:false,command:"fixture hidden command",args:["synthetic-hidden-arg"],env:{},description:"Configured Windows tools; startup held."}]};
    case "list_ollama_models": return ["fixture-local:2b","fixture-local:4b"];
    case "local_chat_list": return sessions;
    case "list_agent_history": return [{id:1,created_ms:1798512000000,updated_ms:1798512001000,goal:["open"],status:"preview",steps:[{label:"open_app",status:"preview"}]}];
    case "list_available_tools": return [];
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

                page.locator("#agent-history-select").select_option("1")
                expect(page.get_by_text("Read-only summary.", exact=False)).to_be_visible()
                checks.append("agent-history-readonly")
                shot("agent-history-dark-en.png")

                nav("Models")
                expect(page.get_by_text("fixture-local:4b", exact=True)).to_be_visible()
                expect(page.get_by_text("Ultra-Fast", exact=True)).to_have_count(0)
                checks.append("model-discovery-fixture")
                shot("models-dark-en.png")

                nav("Tools")
                expect(page.get_by_role("button", name="Startup held").first).to_be_disabled()
                expect(page.get_by_text("synthetic-hidden-arg", exact=False)).to_have_count(0)
                checks.append("held-tool-start")
                shot("tools-dark-en.png")

                nav("Settings")
                page.get_by_role("button", name="Light", exact=True).click()
                expect(page.locator("html")).to_have_attribute("data-theme", "light")
                checks.append("appearance-light")
                shot("settings-light-en.png")

                nav("Chat")
                expect(page.get_by_role("textbox", name="Message", exact=True)).to_have_value("Draft A")
                shot("chat-light-en.png")

                nav("Settings")
                page.get_by_role("button", name="العربية", exact=True).click()
                expect(page.locator("html")).to_have_attribute("dir", "rtl")
                shot("settings-light-ar.png")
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

                calls = page.evaluate("window.__fixtureCalls")
                # Reject *any* native mutation or execution attempt, even if app caught fixture error.
                assert set(calls) <= ALLOWED_CALLS, "Unexpected synthetic IPC command"
                assert set(("get_app_config", "local_chat_list", "list_agent_history",
                            "list_ollama_models", "save_app_config")) <= set(calls), "Fixture not exercised"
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
