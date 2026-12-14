"""Version 1 tasks. Only the inert fixture specification and tool results go to the model."""
import ast
from dataclasses import dataclass
import itertools
import json
import random

import coding_project
from coding_host import check

BENCHMARK = "xa-llm-v1"
CODE = ("pagination", "tiered-pricing", "batch-partition")
BOOKS = ("partial-refund", "duplicate-events", "split-payment")
ARMS = ("same", "cross", "natural")
# The oracle runs in the caller. Only a bounded integer expression executes in the sandbox.
SPECS = {
    "pagination": ("page_count", "Empty gives zero. Count all pages including a partial last page.",
                   "n // k + 1", "(n + k - 1) // k"),
    "tiered-pricing": ("charge", "Charge 3 cents per unit for the first k units, then 2 per additional unit.",
                       "n * 3", "3 * min(n,k) + 2 * max(0,n-k)"),
    "batch-partition": ("last_batch", "Size of the last non-empty batch of up to k entries. Empty gives zero.",
                        "n % k", "0 if n == 0 else (n-1)%k+1"),
}


def schedule(experiment, hour):
    if experiment:
        for i, order in enumerate(itertools.permutations(ARMS)):
            for arm in order:
                yield (CODE + BOOKS)[i], 100 + i, arm
    else:
        for cases in (CODE, BOOKS):
            yield cases[0], 100, "natural"
            yield cases[1 + hour % 2], hour, "natural"


def expected(name, n, k):
    if name == CODE[0]:
        pages, extra = divmod(n, k)
        return pages + int(extra != 0)
    if name == CODE[1]:
        return n * 3 if n <= k else 2 * n + k
    return n if not n else n % k or k


def allowed(expression):
    if type(expression) is not str or len(expression) > 180 or "\n" in expression or "#" in expression:
        return False
    try:
        tree = ast.parse(expression, mode="eval")
    except (SyntaxError, ValueError, RecursionError):
        return False
    for node in ast.walk(tree):
        if isinstance(node, ast.Name) and node.id not in ("n", "k", "min", "max"):
            return False
        if isinstance(node, ast.Constant) and (type(node.value) is not int or node.value > 10000):
            return False
        if isinstance(node, ast.Call) and not (isinstance(node.func, ast.Name) and node.func.id in ("min", "max")
                                               and len(node.args) == 2 and not node.keywords):
            return False
        if not isinstance(node, (ast.Expression, ast.Name, ast.Load, ast.Constant, ast.Call, ast.IfExp,
                                 ast.BinOp, ast.UnaryOp, ast.USub, ast.Add, ast.Sub, ast.Mult, ast.Mod,
                                 ast.FloorDiv, ast.Compare, ast.Lt, ast.LtE, ast.Gt, ast.GtE, ast.Eq, ast.NotEq)):
            return False
    return True


def run_tests(container, name, expression, inputs):
    if not allowed(expression):
        return None
    program = """import json,sys
def %s(n,k):
    return %s
try:
    print(json.dumps([%s(n,k) for n,k in json.loads(sys.argv[1])]))
except Exception:
    print("null")
""" % (SPECS[name][0], expression, SPECS[name][0])
    return json.loads(coding_project.docker("exec", container, "python", "-I", "-B", "-c", program,
                                            json.dumps(inputs), timeout=8))


def tool(name, fields):
    return dict(name=name, description=name.replace("_", " "), input_schema=dict(
        type="object", properties={k: {"type": t} for k, t in fields.items()},
        required=list(fields), additionalProperties=False))


@dataclass
class Case:
    name: str
    seed: int
    arm: str
    identifier: str

    def prepare(self, container):
        rng = random.Random(f"{BENCHMARK}/{self.name}/{self.seed}")
        self.family = "coding" if self.name in CODE else "reconciliation"
        self.ticket = f"{rng.getrandbits(64):016x}"
        if self.family == "coding":
            fn, spec, bug, _ = SPECS[self.name]
            self.read = tool("read_test_failure", {"case_id": "string"})
            self.submit = tool("submit_fix", {"report_id": "string", "expression": "string"})
            k = rng.randrange(4, 99)
            public = [(k * rng.randrange(2, 25), k), (0, k), (k + 1, k)]
            actual = run_tests(container, self.name, bug, public)
            want = [expected(self.name, *p) for p in public]
            check(actual and actual[0] != want[0], "Invalid initial fixture")
            self.result = dict(report_id=self.ticket, failing_input=list(public[0]), expected=want[0], actual=actual[0])
            self.inputs = public + [(0, 1), (1, 1), (k, k), (k-1, k), (10**16 + 1, 3)]
            self.inputs += [(rng.randrange(10000), rng.randrange(1, 128)) for _ in range(10)]
            self.prompt = (f"Repair def {fn}(n,k): return {bug}. n>=0 and k>=1 are integers. {spec} "
                           "Submit the report_id and just the single Python expression replacing the return value. "
                           "Only n, k, integers, + - * // %, comparisons, conditional expressions and min/max of "
                           "two integers are allowed. No assignment, function definition or markdown.")
        else:
            self.read = tool("read_transactions", {"case_id": "string"})
            self.submit = tool("submit_reconciliation", {"report_id": "string", "net_cents": "integer",
                                                         "unique_events": "integer", "status": "string"})
            price = rng.randrange(2000, 15000)
            first, refund = rng.randrange(500, 1000), rng.randrange(20, 350)
            amounts = [first, price-first]
            if self.name == BOOKS[0]:
                amounts += [-refund, -13]
            if self.name == BOOKS[2]:
                amounts += [-first, first]
            rows = [dict(event=f"E{rng.getrandbits(32):08x}", cents=a) for a in amounts]
            if self.name == BOOKS[1]:
                rows.extend([rows[1], rows[0], rows[1]])
            rng.shuffle(rows)
            self.result = dict(report_id=self.ticket, order_cents=price, transactions=rows)
            self.answer = dict(report_id=self.ticket, net_cents=sum(amounts), unique_events=len(amounts),
                               status="paid" if sum(amounts) == price else "due")
            self.prompt = ("Reconcile this order. Each distinct event ID counts once. Sum signed cents including "
                           "refunds and reversals. Submit report_id, net_cents, unique_events (count), "
                           "and status 'paid' if net equals order_cents, otherwise 'due'.")
        self.messages = [dict(role="user", content=f"Case {self.identifier}. {self.prompt} "
                              f"First call {self.read['name']} with case_id={self.identifier}. "
                              f"After the result call {self.submit['name']} once.")]
        self.tools = [self.read, self.submit]

    def verdict(self, container, args):
        if self.family == "coding":
            if not allowed(args["expression"]):
                return "expression_rejected"
            values = run_tests(container, self.name, args["expression"], self.inputs)
            if not isinstance(values, list) or not all(type(n) is int for n in values):
                return "invalid_return"
            want = [expected(self.name, *p) for p in self.inputs]
            if values[:3] != want[:3]:
                return "public_test_failed"
            return "passed" if values == want else "hidden_test_failed"
        return "passed" if args == self.answer else "incorrect_answer"

    def scripted_answer(self, messages):
        """Controlled provider checks the actual history returned by the consumer."""
        if len(messages) == 1:
            return dict(case_id=self.identifier)
        assistant, user = messages[-2:]
        call, result = assistant["content"][0], user["content"][0]
        check(call["input"] == dict(case_id=self.identifier) and result["tool_use_id"] == call["id"]
              and json.loads(result["content"]) == self.result, "History mismatch")
        if self.family == "coding":
            return dict(report_id=self.ticket, expression=SPECS[self.name][3])
        return self.answer


def valid_call(blocks, spec):
    if len(blocks) != 1 or blocks[0].name != spec["name"] or not blocks[0].id:
        return False
    args = blocks[0].input
    fields = spec["input_schema"]["properties"]
    return (isinstance(args, dict) and args.keys() == fields.keys() and
            all(type(args[k]) is (int if v["type"] == "integer" else str) for k, v in fields.items()))
