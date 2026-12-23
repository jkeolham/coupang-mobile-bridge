#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Code.gs 큐 로직을 Apps Script 없이 그대로 돌려 보는 시험 하네스

V8(py-mini-racer) 안에서 Code.gs 를 읽어 들이고, Apps Script 전역 객체
(PropertiesService / LockService / ContentService / Utilities)만 흉내 냅니다.
실제 배포 전에 큐 상태 전이(lease, 재배달, 완료, 청크 저장)를 확인할 때 씁니다.

    pip3 install py-mini-racer
    python3 apps-script/tests/queue_test.py
"""

import json
import os
import sys

try:
    from py_mini_racer import py_mini_racer
except ImportError:
    print("py-mini-racer 가 필요합니다: pip3 install py-mini-racer")
    sys.exit(2)

HERE = os.path.dirname(os.path.abspath(__file__))
CODE_PATH = os.path.abspath(os.path.join(HERE, "..", "Code.gs"))

SHIM = r"""
// ── Apps Script 전역 객체 흉내 ─────────────────────────────────────────
var __props = {};
var __logs = [];

var PropertiesService = {
  getScriptProperties: function () {
    return {
      getProperty: function (k) { return Object.prototype.hasOwnProperty.call(__props, k) ? __props[k] : null; },
      setProperty: function (k, v) { __props[k] = String(v); },
      deleteProperty: function (k) { delete __props[k]; }
    };
  }
};

var LockService = {
  getScriptLock: function () {
    return { tryLock: function () { return true; }, releaseLock: function () {} };
  }
};

var ContentService = {
  MimeType: { JSON: 'application/json' },
  createTextOutput: function (text) {
    var out = { text: text, mimeType: 'text/plain' };
    out.setMimeType = function (m) { out.mimeType = m; return out; };
    return out;
  }
};

var Utilities = {
  getUuid: function () { return '12345678-1234-1234-1234-1234567890ab'; },
  formatDate: function (date, tz, fmt) {
    var p = function (n) { return (n < 10 ? '0' : '') + n; };
    return String(date.getFullYear()) + p(date.getMonth() + 1) + p(date.getDate()) + '_' +
           p(date.getHours()) + p(date.getMinutes()) + p(date.getSeconds());
  },
  sleep: function () {}
};

var Logger = { log: function (s) { __logs.push(String(s)); } };

// ── 호출 도우미 ────────────────────────────────────────────────────────
function __get(paramJson) {
  var r = doGet({ parameter: JSON.parse(paramJson) });
  return r.text;
}
function __post(bodyJson) {
  var r = doPost({ parameter: {}, postData: { contents: bodyJson } });
  return r.text;
}
function __expire(jobId) {
  var job = readJson_('j:' + jobId);
  job.leased_until = Date.now() - 1000;
  writeJson_('j:' + jobId, job);
  return 'ok';
}
function __ageJob(jobId, ms) {
  var job = readJson_('j:' + jobId);
  job.finished_at = Date.now() - ms;
  writeJson_('j:' + jobId, job);
  return 'ok';
}
function __propCount() { return Object.keys(__props).length; }
"""

failures = []
total_checks = [0]


def check(name, cond, detail=""):
    total_checks[0] += 1
    if cond:
        print("  PASS  " + name)
    else:
        print("  FAIL  " + name + (" — " + str(detail) if detail else ""))
        failures.append(name)


def main():
    ctx = py_mini_racer.MiniRacer()
    ctx.eval(SHIM)
    ctx.eval(open(CODE_PATH, encoding="utf-8").read())

    token = json.loads(json.dumps(ctx.eval("setup()")))
    check("setup() 이 토큰을 만든다", isinstance(token, str) and token.startswith("coupang_"), token)

    get = lambda **p: json.loads(ctx.eval("__get(%s)" % json.dumps(json.dumps(p))))
    post = lambda **b: json.loads(ctx.eval("__post(%s)" % json.dumps(json.dumps(b))))

    # 토큰
    r = get(action="health", token="wrong")
    check("잘못된 토큰 거부", r.get("error") == "unauthorized", r)
    r = get(action="health", token=token)
    check("health: 빈 큐", r.get("ok") and r["queue"]["pending"] == 0, r)

    # 적재
    r = post(action="enqueue", token=token, type="search", params={"query": "감자전분", "limit": 3})
    check("search 적재", r.get("status") == "QUEUED" and r.get("job_id"), r)
    job1 = r.get("job_id")
    r = post(action="enqueue", token=token, type="nope", params={})
    check("허용되지 않은 type 거부", r.get("error") == "bad_type", r)
    r = post(action="enqueue", token=token, type="search", params={"q": "x" * 5000})
    check("너무 큰 params 거부", r.get("error") == "params_too_large", r.get("error"))

    # 폴링 + lease
    r = get(action="poll", token=token)
    check("poll 이 작업을 준다", r.get("job", {}).get("id") == job1 and r["job"]["type"] == "search", r)
    r = get(action="poll", token=token)
    check("lease 중에는 같은 작업을 다시 주지 않는다", r.get("job") is None, r)

    ctx.eval("__expire(%s)" % json.dumps(job1))
    r = get(action="poll", token=token)
    check("lease 만료 후 재배달된다", r.get("job", {}).get("id") == job1 and r["job"]["attempts"] == 2, r)

    # 완료 + 결과
    big_items = [{"product_id": str(i), "name": "상품" + str(i), "price": 1000 + i,
                  "url": "https://www.coupang.com/vp/products/" + str(i)} for i in range(120)]
    result = {"ok": True, "type": "search", "query": "감자전분", "count": len(big_items), "items": big_items}
    r = post(action="complete", token=token, job_id=job1, ok=True, result=result)
    check("결과 보고", r.get("status") == "done", r)
    r = post(action="complete", token=token, job_id=job1, ok=True, result=result)
    check("중복 보고는 멱등", r.get("duplicate") is True, r)

    r = get(action="result", token=token, job_id=job1)
    check("결과 조회: done", r.get("done") is True and r.get("ok_result") is True, r.get("status"))
    check("큰 결과가 청크로 저장·복원된다", r.get("result", {}).get("count") == 120
          and r["result"]["items"][119]["name"] == "상품119", (r.get("result") or {}).get("count"))

    r = get(action="wait", token=token, job_id=job1, timeout=2)
    check("이미 끝난 작업 wait 는 즉시 반환", r.get("done") is True, r.get("status"))

    # 아직 안 끝난 작업 wait
    r = post(action="enqueue", token=token, type="product", params={"product_id": "7654321"})
    job2 = r.get("job_id")
    r = get(action="wait", token=token, job_id=job2, timeout=1)
    check("대기 중 작업 wait 는 pending 으로 반환", r.get("pending") is True, r)

    # 취소
    r = get(action="cancel", token=token, job_id=job2)
    check("취소", r.get("status") == "canceled", r)
    r = get(action="result", token=token, job_id=job2)
    check("취소된 작업은 done 이 아니다", r.get("done") is False and r.get("status") == "canceled", r.get("status"))

    # recent / purge
    r = get(action="recent", token=token, limit=5)
    check("recent 는 완료 작업만", r.get("count") == 1 and r["jobs"][0]["job_id"] == job1, r)
    ctx.eval("__ageJob(%s, 7200000)" % json.dumps(job1))
    r = get(action="purge", token=token)
    check("TTL 지난 완료 작업 정리", r.get("removed") == 1, r)
    r = get(action="result", token=token, job_id=job1)
    check("정리된 작업은 조회 불가", r.get("error") == "job_not_found", r)

    r = get(action="bogus", token=token)
    check("알 수 없는 action", r.get("error") == "unknown_action", r)

    # v2.5 네이버: ① 새 type(naver_*) ② 기존 type + params.site="naver" 두 경로 모두 큐를 통과해야 합니다.
    r = post(action="enqueue", token=token, type="naver_search", params={"query": "신라면", "limit": 5})
    check("naver_search 적재", r.get("status") == "QUEUED" and r.get("job_id"), r)
    naver_job = r.get("job_id")
    r = get(action="poll", token=token)
    check("naver_search 는 site=naver 로 정규화된다",
          r.get("job", {}).get("type") == "naver_search" and r["job"]["params"].get("site") == "naver", r)
    r = post(action="complete", token=token, job_id=naver_job, ok=True,
             result={"ok": True, "type": "naver_search", "site": "naver", "query": "신라면",
                     "count": 1, "items": [{"product_id": "9747895127", "name": "농심 신라면",
                                             "url": "https://brand.naver.com/nongshim/products/9747895127"}]})
    check("naver_search 결과 보고", r.get("status") == "done", r)
    r = get(action="recent", token=token, limit=5)
    naver_summary = [j for j in r.get("jobs", []) if j.get("job_id") == naver_job]
    check("recent 요약에 site=naver", bool(naver_summary) and naver_summary[0]["summary"].get("site") == "naver",
          naver_summary)

    # 재배포 전 우회: 기존 type(search) + params.site="naver"
    r = post(action="enqueue", token=token, type="search", params={"query": "삼다수", "site": "naver"})
    check("search + site=naver 적재(재배포 전 경로)", r.get("status") == "QUEUED", r)
    legacy_naver = r.get("job_id")
    r = get(action="poll", token=token)
    check("poll 이 type=search 와 params.site=naver 를 그대로 전달",
          r.get("job", {}).get("type") == "search" and r["job"]["params"].get("site") == "naver", r)
    post(action="complete", token=token, job_id=legacy_naver, ok=True,
         result={"ok": True, "type": "naver_search", "site": "naver", "query": "삼다수", "count": 0, "items": []})
    r = get(action="recent", token=token, limit=5)
    legacy_summary = [j for j in r.get("jobs", []) if j.get("job_id") == legacy_naver]
    check("기존 type 이라도 결과가 naver 면 요약에 site=naver",
          bool(legacy_summary) and legacy_summary[0]["summary"].get("site") == "naver", legacy_summary)

    r = get(action="health", token=token)
    check("health 에 네이버 type·site 안내",
          "naver_search" in (r.get("allowed_types") or []) and r.get("sites", {}).get("naver") is True, r)

    # v2.13 대한항공: kal_* type 적재·site 정규화·요약·health 안내
    r = post(action="enqueue", token=token, type="kal_book_prepare",
             params={"passengers": [{"last_name": "HAM", "first_name": "GILDONG"}]})
    check("kal_book_prepare 적재", r.get("status") == "QUEUED" and r.get("job_id"), r)
    kal_job = r.get("job_id")
    r = get(action="poll", token=token)
    check("kal_* 는 site=koreanair 로 정규화된다",
          r.get("job", {}).get("type") == "kal_book_prepare" and r["job"]["params"].get("site") == "koreanair", r)
    r = post(action="complete", token=token, job_id=kal_job, ok=True,
             result={"ok": True, "type": "kal_book_prepare", "site": "koreanair", "status": "payment_ready",
                     "final_amount": 1289000, "currency": "KRW", "awaiting_confirm": True})
    check("kal_book_prepare 결과 보고", r.get("status") == "done", r)
    r = get(action="recent", token=token, limit=5)
    kal_sum = [j for j in r.get("jobs", []) if j.get("job_id") == kal_job]
    check("recent 요약에 site=koreanair", bool(kal_sum) and kal_sum[0]["summary"].get("site") == "koreanair", kal_sum)

    r = post(action="enqueue", token=token, type="kal_issue",
             params={"confirm": False, "flight_no": "KE703"})
    check("kal_issue 적재", r.get("status") == "QUEUED", r)
    kal_issue = r.get("job_id")
    get(action="poll", token=token)
    r = post(action="complete", token=token, job_id=kal_issue, ok=True,
             result={"ok": True, "type": "kal_issue", "site": "koreanair", "status": "needs_confirm",
                     "final_amount": 1289000, "payment_clicked": False})
    r = get(action="recent", token=token, limit=5)
    kal_sum = [j for j in r.get("jobs", []) if j.get("job_id") == kal_issue]
    check("kal_issue 요약에 status·payment_clicked",
          bool(kal_sum) and kal_sum[0]["summary"].get("status") == "needs_confirm"
          and kal_sum[0]["summary"].get("payment_clicked") is False, kal_sum)

    r = get(action="health", token=token)
    check("health 에 대한항공 type·site 안내",
          "kal_issue" in (r.get("allowed_types") or []) and r.get("sites", {}).get("koreanair") is True, r)

    # 재배포 전 우회: 기존 type(search) + params.site="koreanair"
    r = post(action="enqueue", token=token, type="search",
             params={"origin": "ICN", "destination": "NRT", "depart_date": "2026-12-30", "site": "koreanair"})
    check("search + site=koreanair 적재(재배포 전 경로)", r.get("status") == "QUEUED", r)
    kal_legacy = r.get("job_id")
    r = get(action="poll", token=token)
    check("poll 이 search + site=koreanair 를 그대로 전달",
          r.get("job", {}).get("type") == "search" and r["job"]["params"].get("site") == "koreanair", r)
    post(action="complete", token=token, job_id=kal_legacy, ok=True,
         result={"ok": True, "type": "kal_search", "site": "koreanair", "origin": "ICN", "destination": "NRT",
                 "depart_date": "2026-12-30", "mode": "paid", "count": 2, "flights": [{"flight_no": "KE703"}]})
    r = get(action="recent", token=token, limit=5)
    legacy_kal = [j for j in r.get("jobs", []) if j.get("job_id") == kal_legacy]
    check("기존 type 이라도 결과가 kal_search 면 요약에 site=koreanair",
          bool(legacy_kal) and legacy_kal[0]["summary"].get("site") == "koreanair"
          and legacy_kal[0]["summary"].get("first") == "KE703", legacy_kal)

    print("\n결과: %d/%d 통과" % (total_checks[0] - len(failures), total_checks[0]))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
