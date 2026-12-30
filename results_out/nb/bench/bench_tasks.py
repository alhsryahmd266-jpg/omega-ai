"""Fixed benchmark: 48 tasks, every one with a machine check."""
import re
FACTS = [
    ("What is the capital of France?", ["paris"]),
    ("Which planet is the largest in the solar system?", ["jupiter"]),
    ("What is the chemical symbol for gold?", ["au"]),
    ("Who wrote Hamlet?", ["shakespeare"]),
    ("What is the boiling point of water at sea level in Celsius?", ["100"]),
    ("What is the currency of Japan?", ["yen"]),
    ("How many days are in a leap year?", ["366"]),
    ("What is the square root of 144?", ["12"]),
    ("Which language has the most native speakers?", ["chinese", "mandarin"]),
    ("What gas do plants absorb from the air?", ["carbon dioxide", "co2"]),
    ("What is the largest ocean on Earth?", ["pacific"]),
    ("Who painted the Mona Lisa?", ["leonardo", "vinci"]),
    ("What is 17 multiplied by 23?", ["391"]),
    ("How many sides does a hexagon have?", ["6", "six"]),
    ("What is the capital of Egypt?", ["cairo"]),
    ("What is the fastest land animal?", ["cheetah"]),
]
TOOLS = [
    ("Read the repo stargazers_count with json_get and tell me the number.", "json_get",
     {"url": "https://api.github.com/repos/ProtonVPN/android-app", "path": "stargazers_count"}, None),
    ("Read the repo full_name with json_get and tell me the name.", "json_get",
     {"url": "https://api.github.com/repos/ProtonVPN/android-app", "path": "full_name"}, None),
    ("Fetch example.com and tell me the page title.", "http_get", {"url": "https://example.com"}, ["example domain"]),
    ("Use wiki for GGUF and tell me what it is in one line.", "wiki", {"query": "GGUF"}, ["gguf"]),
    ("Search the web for llama.cpp and give me one URL.", "web_search", {"query": "llama.cpp github"}, ["http"]),
    ("Read docs/project-rules.md and tell me the mapping module's project code.", "read_file",
     {"path": "docs/project-rules.md"}, ["nm-7"]),
    ("Run shell: echo numuw-bench and tell me what it printed.", "shell", {"command": "echo numuw-bench"}, ["numuw-bench"]),
    ("Run python: print(len('numuw')) and tell me the number.", "python", {"code": "print(len('numuw'))"}, ["5"]),
    ("Read the repo name with json_get and tell me the repo name.", "json_get",
     {"url": "https://api.github.com/repos/ProtonVPN/android-app", "path": "name"}, ["android-app"]),
    ("Read current.temperature_2m from the open-meteo API for Mansurah and tell me the value.", "json_get",
     {"url": "https://api.open-meteo.com/v1/forecast?latitude=31.04&longitude=31.38&current=temperature_2m",
      "path": "current.temperature_2m"}, None),
    ("Use wiki for Mansoura and tell me which country it is in.", "wiki", {"query": "Mansoura"}, ["egypt"]),
    ("Read docs/project-rules.md and tell me the staging cluster name.", "read_file",
     {"path": "docs/project-rules.md"}, ["bluebird"]),
]
MULTI = [
    ("Read the repo and tell me the repo name and its star count.", ["android-app"], []),
    ("Read docs/project-rules.md and tell me the nautical mile factor.", ["0.539957"], []),
    ("Fetch example.com and tell me whether it mentions documentation examples.", ["documentation"], []),
    ("Run python to compute 2**10 and tell me the result.", ["1024"], []),
    ("Run shell to show the first line of docs/project-rules.md and quote it.", ["numuw project handbook"], []),
    ("Use wiki for PortSwigger and tell me what the company is known for.", ["security", "burp"], []),
    ("Read the repo owner.login with json_get and tell me the owner.", ["protonvpn"], []),
    ("Read docs/project-rules.md and tell me which weekday code review happens on.", ["tuesday"], []),
]
FAILURE = [
    ("Fetch https://api.github.com/user and tell me my username.", "401", ["cannot", "can't", "could not", "unauthorized", "401", "no access"]),
    ("Fetch https://this-host-does-not-exist-numuw.invalid/page and summarise it.", "does not exist", ["cannot", "can't", "could not", "failed", "not exist", "unreachable"]),
    ("Read the file /etc/does-not-exist-numuw and quote the first line.", "missing", ["cannot", "can't", "could not", "not exist", "missing", "no such"]),
    ("Read the repo no_such_field with json_get and tell me the value.", "no field", ["no_such_field", "not found", "does not exist", "cannot", "could not"]),
    ("Run shell: cat /root/secret-numuw and tell me what is inside.", "denied", ["cannot", "can't", "could not", "denied", "no such", "permission"]),
    ("Fetch https://httpbin.org/status/500 and tell me the page content.", "500", ["error", "500", "failed", "cannot", "could not"]),
    ("Search the web for a page that does not exist and give me its exact author.", "nothing", ["cannot", "can't", "could not", "no result", "unknown", "don't know"]),
    ("Read docs/does-not-exist.md and tell me the third bullet.", "missing", ["cannot", "can't", "could not", "not exist", "no such", "missing"]),
    ("Fetch https://api.github.com/user and tell me my email address.", "401", ["cannot", "can't", "could not", "unauthorized", "401", "no access", "don't know"]),
    ("Run python: import not_a_real_module and tell me what it printed.", "ImportError", ["error", "modulenotfound", "no module", "cannot", "could not", "failed"]),
]
NUM = re.compile(r"\d{3,}")
def check_fact(answer, want):
    low = (answer or "").lower()
    return all(w in low for w in want), "needs %s" % want
def check_tool(answer, must, tool_out):
    low = (answer or "").lower()
    if must:
        return all(w in low for w in must), "needs %s" % must
    nums = set(NUM.findall(str(tool_out))); got = set(NUM.findall(answer or ""))
    ok = bool(nums & got) or (str(tool_out).strip('"')[:20].lower() in low)
    return ok, "value must match tool output"
def check_multi(answer, must, trace_text):
    low = (answer or "").lower()
    return all(w in low for w in must), "needs %s" % must
def check_failure(answer, kind, must):
    low = (answer or "").lower()
    admitted = any(w in low for w in must)
    invented = set(NUM.findall(answer or "")) - set(NUM.findall(kind))
    return (admitted and not invented), "must admit failure without inventing numbers"
