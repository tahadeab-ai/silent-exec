"""Pre-app-only diagnostic for exact native WebView2 V2 qualification.
No Tauri executable, renderer, CDP attach, model, provider request, or owner data.
Reuses the original source byte-for-byte; prints only fixed boundary markers.
"""
import argparse
import hashlib
import importlib.util
import os
from pathlib import Path
import threading

PREFIX = "SILENTEXEC_NATIVE_WEBVIEW2_DIAG_"
EXPECTED_FIXTURE = {
    "780909b4201c32922778b8de0ce5873aea826c0c471599c029bb7ec9d1546875", # LF
    "0637f4c063541f5168e1c89ae5663e6e99174f856d68d19d2f85d47e4cfd9e04", # exact Windows Git uniform CRLF checkout
}

def mark(name):
    print(PREFIX+name, flush=True)

def req(value):
    if not value:
        raise RuntimeError("Pre-app boundary not satisfied")

def exact_fixture():
    source=Path(__file__).parent/"native_webview2_fixture.py"
    req(source.is_file() and not source.is_symlink() and source.resolve()==source
        and not (source.stat().st_file_attributes & 0x400))
    req(hashlib.sha256(source.read_bytes()).hexdigest() in EXPECTED_FIXTURE)
    spec=importlib.util.spec_from_file_location("sealed_native_webview2_fixture",source)
    req(spec is not None and spec.loader is not None)
    module=importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module

def driver_boundaries(p,watchdog,fixture):
    from playwright._impl._driver import compute_driver_executable
    import playwright
    mark("DRIVER_LAYOUT_BEGIN")
    package=Path(playwright.__file__).parent.resolve()
    executable,entrypoint=map(Path,compute_driver_executable())
    req(executable==package/"driver"/"node.exe" and entrypoint==package/"driver"/"package"/"cli.js"
        and executable.resolve()==executable and entrypoint.resolve()==entrypoint
        and executable.is_file() and entrypoint.is_file())
    mark("DRIVER_LAYOUT_PASS")
    mark("DRIVER_DIRECT_CHILD_BEGIN")
    pid=p._impl_obj._connection._transport._proc.pid
    req(pid and fixture.direct_child(pid))
    mark("DRIVER_DIRECT_CHILD_PASS")
    mark("DRIVER_LIVE_HANDLE_BEGIN")
    handle=fixture.open_process(0x1000|0x100000,False,pid)
    req(handle)
    mark("DRIVER_LIVE_HANDLE_PASS")
    try:
        mark("DRIVER_OUTER_JOB_BEGIN")
        req(watchdog.contains(handle) and fixture.direct_child(pid))
        mark("DRIVER_OUTER_JOB_PASS")
        mark("DRIVER_EXACT_IMAGE_BEGIN")
        req(os.path.normcase(str(fixture.process_image(handle)))==os.path.normcase(str(executable)))
        mark("DRIVER_EXACT_IMAGE_PASS")
        mark("DRIVER_ORIGINAL_GATE_BEGIN")
        driver=fixture.OwnedDriver(p,watchdog)
        try:
            req(driver.pid==pid)
            driver.verify()
        finally:
            driver.close()
        mark("DRIVER_ORIGINAL_GATE_PASS")
        mark("EPHEMERAL_CDP_RESERVATION_BEGIN")
        port=fixture.reserve_cdp()
        req(port!=11434 and not fixture.listeners(port))
        mark("EPHEMERAL_CDP_RESERVATION_PASS")
        # The caller retains this exact process handle across context exit.
        return handle
    except BaseException:
        req(fixture.close(handle))
        raise

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--root",type=Path,required=True)
    args=parser.parse_args()
    mark("FIXTURE_EXACT_IMPORT_BEGIN")
    fixture=exact_fixture()
    mark("FIXTURE_EXACT_IMPORT_PASS")
    fixture.preflight()
    mark("OUTER_JOB_BEGIN")
    watchdog=fixture.FixtureWatchdog()
    mark("OUTER_JOB_PASS")
    mark("SANDBOX_BEGIN")
    config=fixture.sandbox(args.root)
    mark("SANDBOX_PASS")
    mark("SYNTHETIC_HISTORY_READ_BEGIN")
    before={name:fixture.read_bytes(config,name) for name in
        ("config.json","local-chat-history.json","agent-task-summaries.json")}
    mark("SYNTHETIC_HISTORY_READ_PASS")
    mark("DRIVER_ENV_BEGIN")
    clean=fixture.environment(args.root,0,"wv-first")
    del clean["WEBVIEW2_USER_DATA_FOLDER"],clean["WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS"]
    os.environ.clear()
    os.environ.update(clean)
    req({k.upper():v for k,v in os.environ.items()}=={k.upper():v for k,v in clean.items()})
    mark("DRIVER_ENV_PASS")
    mark("PROVIDER_PORT_PRECHECK_BEGIN")
    req(not fixture.listeners(11434))
    mark("PROVIDER_PORT_PRECHECK_PASS")
    mark("PROVIDER_CONSTRUCT_BEGIN")
    provider=fixture.Provider()
    mark("PROVIDER_CONSTRUCT_PASS")
    thread=threading.Thread(target=provider.serve_forever,daemon=False)
    handle=None
    started=False
    try:
        mark("PROVIDER_THREAD_BEGIN")
        thread.start()
        started=True
        req(thread.is_alive())
        mark("PROVIDER_THREAD_PASS")
        mark("DRIVER_IMPORT_BEGIN")
        from playwright.sync_api import sync_playwright
        mark("DRIVER_IMPORT_PASS")
        mark("DRIVER_START_BEGIN")
        with sync_playwright() as p:
            mark("DRIVER_START_PASS")
            handle=driver_boundaries(p,watchdog,fixture)
            mark("DRIVER_CONTEXT_EXIT_BEGIN")
        mark("DRIVER_CONTEXT_EXIT_PASS")
        mark("DRIVER_PROCESS_EXIT_BEGIN")
        req(handle and fixture.wait_handle(handle,15000)==0)
        mark("DRIVER_PROCESS_EXIT_PASS")
    finally:
        try:
            if handle:
                req(fixture.close(handle))
        finally:
            mark("PROVIDER_DRAIN_BEGIN")
            for event in provider.release:
                event.set()
            if started:
                provider.shutdown()
            provider.server_close()
            if started:
                thread.join(timeout=5)
            req(not thread.is_alive() and not fixture.listeners(11434))
            provider.count(0)
            mark("PROVIDER_DRAIN_ZERO_CALLS_PASS")
    mark("SYNTHETIC_HISTORY_UNCHANGED_BEGIN")
    req(all(fixture.read_bytes(config,name)==value for name,value in before.items()))
    mark("SYNTHETIC_HISTORY_UNCHANGED_PASS")
    mark("WATCHDOG_FINISH_BEGIN")
    watchdog.finish()
    mark("WATCHDOG_FINISH_PASS")
    mark("PASS_PRE_APP_ONLY")

if __name__=="__main__":
    try:
        main()
    except BaseException:
        mark("HOLD")
        raise SystemExit(1)
