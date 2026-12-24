#!/usr/bin/env python3
"""Check the shipped schemas against the rules the apps rely on.

The apps assert these in Kotlin, against the copies they ship with. That protects a *build* — it
cannot protect an edit pushed to the repository, which reaches every install on the next check
without a compiler or a test suite in between. This script is that missing step, and it is mirrored
into the schemas repository alongside the files so the rules and the files travel together.

Run it over a folder of schemas:

    python3 scripts/validate_schemas.py remote-schemas

Exit code is 1 if anything failed, so it works as a CI gate. Warnings do not fail the run: they are
things worth knowing that a deliberate author may have meant.
"""

from __future__ import annotations

import json
import sys
from pathlib import Path
from urllib.parse import urlsplit

AUTH_STYLES = {"bearer", "query", "oauth2", "none"}
OAUTH_FLOWS = {"pkce", "authorization_code"}

problems: list[str] = []
warnings: list[str] = []


def fail(where: str, message: str) -> None:
    problems.append(f"{where}: {message}")


def warn(where: str, message: str) -> None:
    warnings.append(f"{where}: {message}")


def load(path: Path):
    """The document at `path`, or None once its failure is reported."""
    try:
        doc = json.loads(path.read_text(encoding="utf-8"))
    except UnicodeDecodeError as e:
        fail(path.name, f"not valid UTF-8 — {e}")
        return None
    except json.JSONDecodeError as e:
        fail(path.name, f"not valid JSON — {e}")
        return None
    if not isinstance(doc, dict):
        fail(path.name, "the top level is not an object")
        return None
    return doc


def host(url: str) -> str | None:
    """The host `url` names, or None when it cannot be parsed."""
    try:
        return urlsplit(url).netloc.lower()
    except ValueError:
        return None


def probe_url(endpoint: str, probe: str | None, where: str, field: str = "probe_url") -> str:
    """Resolve a probe the way ProbeSpec.resolve does.

    A probe is always a path, never a URL: it can only ever reach the host the endpoint already
    names, because the request carries that service's credential. An absolute URL, in any letter
    case, is reported and returned as it is, so that the caller sees which host it names.
    """
    if probe is None or probe == "":
        return endpoint
    if probe.lower().startswith(("http://", "https://")):
        fail(where, f"{field} must be a path, not an absolute URL: {probe}")
        return probe
    base = endpoint.rstrip("/")
    if probe.startswith("?"):
        return base + probe
    if probe.startswith("/"):
        return "/".join(base.split("/")[:3]) + probe
    return f"{base}/{probe}"


def check_endpoint(url: str, where: str, field: str = "endpoint") -> None:
    resolved = url.replace("{lang}", "en")
    if not resolved.startswith("https://"):
        fail(where, f"{field} is not https: {url}")
    elif not host(resolved):
        fail(where, f"{field} names no valid host: {url}")


def check_probe(endpoint: str, probe: str | None, where: str, field: str = "probe_url") -> None:
    resolved = probe_url(endpoint.replace("{lang}", "en"), probe, where, field)
    if host(resolved) != host(endpoint.replace("{lang}", "en")):
        fail(where, f"{field} leaves the service's own host: {resolved}")


def auth_style(auth: dict | None) -> str:
    if not auth:
        return "none"
    return str(auth.get("style") or auth.get("type") or "none").lower()


def check_auth(auth: dict | None, where: str) -> None:
    if not auth:
        return
    style = auth_style(auth)
    family = style.split("_")[0] if style.startswith("oauth2") else style
    if family not in AUTH_STYLES:
        fail(where, f"unknown auth style '{style}' — the app implements {sorted(AUTH_STYLES)}")
    if family == "oauth2":
        flow = auth.get("flow") or style.replace("oauth2_", "")
        if flow not in OAUTH_FLOWS:
            fail(where, f"OAuth service declares no flow — expected one of {sorted(OAUTH_FLOWS)}")
        for required in ("authorize_url", "token_url", "redirect_uri"):
            if not auth.get(required):
                fail(where, f"OAuth service is missing {required}")


# --- per-schema rules ------------------------------------------------------------------------


def check_search_definitions(doc, name, engine_keys):
    seen_categories = set()
    for category in doc.get("categories", []):
        cat = category.get("category", "")
        where = f"{name} › {cat or '(unnamed)'}"
        if not cat:
            fail(where, "a category with no name can never be asked for")
        elif cat in seen_categories:
            fail(where, "two categories share a name; the second replaces the first")
        seen_categories.add(cat)

        names = set()
        for provider in category.get("providers", []):
            pname = provider.get("name", "")
            pwhere = f"{where} › {pname or '(unnamed)'}"
            if not pname:
                fail(pwhere, "a provider with no name cannot be selected")
            elif pname in names:
                fail(pwhere, "two providers share a name in one category")
            names.add(pname)

            endpoint = provider.get("endpoint", "")
            if not endpoint:
                fail(pwhere, "a provider with no endpoint has nothing to call")
                continue
            check_endpoint(endpoint, pwhere)
            check_probe(endpoint, provider.get("probe_url"), pwhere)
            check_auth(provider.get("auth"), pwhere)

            if provider.get("requiresApiKey") and auth_style(provider.get("auth")) == "none":
                if not provider.get("shared_key_engine") and "{apiKey}" not in (provider.get("queryTemplate") or ""):
                    fail(pwhere, "requires an API key but never says how it travels")

            borrowed = provider.get("shared_key_engine")
            if borrowed and engine_keys and borrowed not in engine_keys:
                fail(pwhere, f"borrows a credential from '{borrowed}', which no schema declares")

        default = category.get("defaultProvider")
        if default and default not in names:
            fail(where, f"defaultProvider '{default}' is not one of its providers")


def check_engines(doc, name):
    keys = set()
    for key, engine in (doc.get("engines") or {}).items():
        keys.add(key)
        where = f"{name} › {key}"
        endpoint = engine.get("endpoint")
        if endpoint:
            check_endpoint(endpoint, where)
            check_probe(endpoint, engine.get("probe_url"), where)
        check_auth(engine.get("auth"), where)
        if "requires_api_key" in (engine.get("capabilities") or []) and not engine.get("api_key_url"):
            warn(where, "needs an API key but does not say where to get one")
        for model in engine.get("models") or []:
            path = model.get("path") or ""
            if path.startswith("http://"):
                fail(where, f"model '{model.get('id')}' downloads over http: {path}")
    return keys


def check_api_integrations(doc, name):
    for integration in doc.get("integrations", []):
        where = f"{name} › {integration.get('id') or '(no id)'}"
        endpoint = integration.get("endpoint") or integration.get("base_url")
        if not endpoint:
            fail(where, "an integration with no endpoint cannot be reached")
            continue
        check_endpoint(endpoint, where)
        check_probe(endpoint, integration.get("probe_url"), where)
        check_auth(integration.get("auth"), where)


def check_media_services(doc, name):
    defaults = 0
    for backend in doc.get("backends", []):
        where = f"{name} › {backend.get('id') or '(no id)'}"
        defaults += 1 if backend.get("default") else 0
        built_in = backend.get("runtime") == "device_builtin"
        endpoints = backend.get("endpoints") or []
        if built_in and endpoints:
            fail(where, "a built-in backend declares endpoints")
        if not built_in and not endpoints:
            fail(where, "a backend with no endpoints has nothing to reach")
        for endpoint in endpoints:
            check_endpoint(endpoint, where)
            check_probe(endpoint, backend.get("probe_url"), where)
    if doc.get("backends") and defaults != 1:
        fail(name, f"exactly one backend should be the default, found {defaults}")


def check_external_services(doc, name):
    for service in doc.get("services", []):
        where = f"{name} › {service.get('id') or '(no id)'}"
        endpoint = service.get("endpoint") or service.get("baseEndpoint")
        if not endpoint:
            fail(where, "a service with no endpoint cannot be reached")
            continue
        check_endpoint(endpoint, where)
        check_probe(endpoint, service.get("probe_url"), where)
        check_auth(service.get("auth"), where)
        rates = service.get("rates_url")
        if rates:
            # Same rule as a probe: the call carries the credential, so it may only ever reach the
            # host the endpoint already names.
            sample = rates.replace("{key}", "k").replace("{base}", "USD")
            check_probe(endpoint, sample, where, field="rates_url")
            if not service.get("rates_path"):
                warn(where, "declares rates_url but no rates_path; 'rates' is assumed")
        if service.get("success_value") and not service.get("success_field"):
            fail(where, "declares success_value with no success_field to read it from")

        needs_key = service.get("requires_api_key") or service.get("requiresApiKey")
        if needs_key and not (service.get("api_key_url") or service.get("docsUrl")):
            warn(where, "needs an API key but does not say where to get one")


def has_section(doc, key: str, name: str, kind: type = list) -> bool:
    """Whether `doc` holds a section `key` to check; one that is no `kind` of objects is reported."""
    if key not in doc:
        return False
    section = doc[key]
    members = section.values() if isinstance(section, dict) else section
    if isinstance(section, kind) and all(isinstance(member, dict) for member in members):
        return True
    fail(name, f"'{key}' is not {'a list' if kind is list else 'an object'} of objects")
    return False


def main(root: Path) -> int:
    files = sorted(root.rglob("*.json"))
    if not files:
        print(f"No schemas found under {root}")
        return 1

    docs = {path: load(path) for path in files}
    docs = {path: doc for path, doc in docs.items() if doc is not None}

    # Engine keys first: a search provider may borrow a credential from one of them.
    engine_keys: set[str] = set()
    for path, doc in docs.items():
        if has_section(doc, "engines", path.name, dict):
            engine_keys |= check_engines(doc, path.name)

    for path, doc in docs.items():
        name = path.name
        if has_section(doc, "categories", name):
            check_search_definitions(doc, name, engine_keys)
        if has_section(doc, "integrations", name):
            check_api_integrations(doc, name)
        if has_section(doc, "backends", name):
            check_media_services(doc, name)
        if has_section(doc, "services", name):
            check_external_services(doc, name)

    for message in warnings:
        print(f"warning  {message}")
    for message in problems:
        print(f"FAIL     {message}")

    print(f"\n{len(docs)} schema(s) checked · {len(problems)} problem(s) · {len(warnings)} warning(s)")
    return 1 if problems else 0


if __name__ == "__main__":
    # A finding holds characters the locale's encoding may lack; those are printed escaped.
    sys.stdout.reconfigure(errors="backslashreplace")
    target = Path(sys.argv[1] if len(sys.argv) > 1 else "remote-schemas")
    sys.exit(main(target))
