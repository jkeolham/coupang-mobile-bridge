/**
 * 쿠팡 모바일 브리지 — Google Apps Script 경량 큐
 * =================================================
 * 메이(클라이언트) → [이 스크립트: 큐] → N100 relay_poller.py → Tailscale → Z폴드8 앱 → WebView → 쿠팡
 *
 * · AI 개입 없음. 그냥 JSON 큐 + 토큰 인증만 하는 얇은 중계소입니다.
 * · 외부 포트를 열지 않기 때문에 N100은 3~15초 간격으로 GET 폴링만 합니다.
 * · 저장소는 Script Properties(키-값)입니다. 값이 8KB를 넘으면 자동으로 쪼개 담습니다.
 *
 * 배포 방법(자세한 설명은 ../README.md):
 *   1) https://script.google.com → 새 프로젝트 → 이 파일 내용 전체를 Code.gs에 붙여넣기
 *   2) 편집기에서 setup() 한 번 실행 → 실행 로그에 찍히는 토큰을 복사
 *      (또는 프로젝트 설정 → 스크립트 속성에 BRIDGE_TOKEN = 원하는값 직접 추가)
 *   3) 배포 → 새 배포 → 유형 '웹 앱'
 *        실행 계정: 나 / 액세스 권한: 모든 사용자
 *      → 배포 URL(.../exec) 복사
 *   4) 헬스 체크:  curl -sL "<배포URL>?token=<토큰>&action=health"
 */

var CONFIG = {
  TOKEN_PROP: 'BRIDGE_TOKEN',
  FCM_TOKEN_PROP: 'FCM_TOKEN',
  FCM_META_PROP: 'FCM_META',
  FCM_SA_PROP: 'FCM_SA_JSON',
  FCM_OAUTH_CACHE_KEY: 'fcm_access_token_v1',
  JOB_TTL_MS: 60 * 60 * 1000,      // 완료된 작업 보관 시간 (1시간)
  LEASE_MS: 120 * 1000,            // relay/앱이 작업을 가져간 뒤 유효 시간 (재배달 방지)
  CHUNK: 8000,                     // Script Properties 값 1개 최대 길이
  MAX_PARAMS_CHARS: 4000,          // 요청 파라미터 크기 제한
  MAX_RESULT_CHARS: 60000,         // 결과 크기 제한
  MAX_WAIT_SEC: 25,                // wait 액션 최대 대기(초)
  MAX_RECENT: 20,                  // 결과 조회 기본 개수
  INDEX_KEY: 'q:index',
  SEQ_KEY: 'q:seq'
};

var ALLOWED_TYPES = ['search', 'product', 'cart_add', 'open', 'health',
  // v2.1: 폰 WebView 의 쿠키 초기화(차단 쿠키만 / 전체)
  'clear_cookies', 'clear_block_cookies', 'cookie_status',
  // v2.5: 네이버 쇼핑(스마트스토어·브랜드스토어) — 재배포 후 사용 가능
  'naver_search', 'naver_product', 'naver_cart_add', 'naver_login_status',
  // v2.13: 대한항공 예약·발권 — 재배포 후 사용 가능
  'kal_status', 'kal_search', 'kal_mileage', 'kal_reservations',
  'kal_book_prepare', 'kal_issue', 'kal_navigate', 'kal_dom_snapshot'];

/**
 * v2.5 네이버 지원 방식 두 가지
 *   ① type = naver_search / naver_product / naver_cart_add (이 스크립트를 재배포한 뒤)
 *   ② 기존 type(search·product·cart_add) + params.site = 'naver' (재배포 전에도 즉시 동작)
 *      ②는 ALLOWED_TYPES 검사를 그대로 통과하므로 지금 배포본에서도 폰이 네이버로 분기합니다.
 * enqueue_ 는 ① 로 들어온 작업에 params.site='naver' 를 채워 넣어 폰·클라이언트가 같은 규칙을 봅니다.
 */
var NAVER_TYPES = ['naver_search', 'naver_product', 'naver_cart_add', 'naver_login_status'];

/** v2.13 대한항공 — 재배포 전에도 site="koreanair" + 기존 type(search/open/health) 으로 일부 동작 */
var KAL_TYPES = ['kal_status', 'kal_search', 'kal_mileage', 'kal_reservations',
  'kal_book_prepare', 'kal_issue', 'kal_navigate', 'kal_dom_snapshot'];

function normalizeSite_(req, params) {
  var type = String(req.type || '').toLowerCase();
  var site = String(params.site || params.target || '').toLowerCase().trim();
  if (NAVER_TYPES.indexOf(type) >= 0) site = 'naver';
  if (KAL_TYPES.indexOf(type) >= 0) site = 'koreanair';
  if (!site && type === 'search' && params.query && params.naver === true) site = 'naver';
  if (site === 'naver_shopping') site = 'naver';
  if (site === 'coupang_shopping') site = 'coupang';
  if (site === 'kal' || site === 'korean_air') site = 'koreanair';
  if (site) params.site = site;
  return site;
}

/* ------------------------------------------------------------------ */
/* 웹앱 진입점                                                          */
/* ------------------------------------------------------------------ */

function doGet(e) {
  return handle_(e, 'GET');
}

function doPost(e) {
  return handle_(e, 'POST');
}

function doOptions(e) {
  // Apps Script는 커스텀 헤더를 못 넣어서 CORS 프리플라이트는 실제로 도움되지 않습니다.
  // 브라우저 fetch가 아니라 curl/서버에서만 쓰세요.
  return respond_({ ok: true });
}

/**
 * 편집기에서 한 번 실행: 토큰이 없으면 만들어서 로그에 보여 줍니다.
 */
function setup() {
  var props = PropertiesService.getScriptProperties();
  var token = props.getProperty(CONFIG.TOKEN_PROP);
  if (!token) {
    token = 'coupang_' + Utilities.getUuid().replace(/-/g, '').slice(0, 24);
    props.setProperty(CONFIG.TOKEN_PROP, token);
    Logger.log('새 토큰을 만들었습니다: ' + token);
  } else {
    Logger.log('이미 토큰이 있습니다: ' + token);
  }
  Logger.log('다음: 배포 → 새 배포 → 웹 앱 (실행: 나 / 액세스: 모든 사용자) 후 URL을 복사하세요.');
  Logger.log('헬스 체크: curl -sL "<배포URL>?token=' + token + '&action=health"');
  return token;
}

/* ------------------------------------------------------------------ */
/* 라우팅                                                              */
/* ------------------------------------------------------------------ */

function handle_(e, method) {
  var req;
  try {
    req = parseRequest_(e, method);
  } catch (err) {
    return respond_({ ok: false, error: 'bad_json', message: String(err) });
  }

  if (!checkToken_(req.token)) {
    return respond_({ ok: false, error: 'unauthorized' });
  }

  var action = String(req.action || '').toLowerCase();
  try {
    switch (action) {
      case 'health':
      case 'status':
        return respond_(health_());
      case 'register_fcm':
        return respond_(registerFcm_(req));
      case 'enqueue':
        return respond_(enqueue_(req));
      case 'poll':
        return respond_(poll_(req));
      case 'complete':
        return respond_(complete_(req));
      case 'result':
        return respond_(result_(req));
      case 'wait':
        return respond_(wait_(req));
      case 'cancel':
        return respond_(cancel_(req));
      case 'recent':
        return respond_(recent_(req));
      case 'purge':
        return respond_(purge_());
      default:
        return respond_({ ok: false, error: 'unknown_action', action: action });
    }
  } catch (err) {
    return respond_({ ok: false, error: 'server_error', message: String(err) });
  }
}

function parseRequest_(e, method) {
  var req = {};
  if (e && e.parameter) {
    for (var k in e.parameter) {
      if (Object.prototype.hasOwnProperty.call(e.parameter, k)) req[k] = e.parameter[k];
    }
  }
  if (method === 'POST' && e && e.postData && e.postData.contents) {
    var body = JSON.parse(e.postData.contents);
    for (var b in body) {
      if (Object.prototype.hasOwnProperty.call(body, b)) req[b] = body[b];
    }
  }
  return req;
}

function respond_(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}

function checkToken_(given) {
  var expected = PropertiesService.getScriptProperties().getProperty(CONFIG.TOKEN_PROP);
  if (!expected) return false;
  given = String(given == null ? '' : given);
  if (given.length !== expected.length) return false;
  var diff = 0;
  for (var i = 0; i < expected.length; i++) {
    diff |= expected.charCodeAt(i) ^ given.charCodeAt(i);
  }
  return diff === 0;
}

/* ------------------------------------------------------------------ */
/* 액션들                                                              */
/* ------------------------------------------------------------------ */

function health_() {
  var idx = readJson_(CONFIG.INDEX_KEY) || [];
  var counts = { pending: 0, leased: 0, done: 0, canceled: 0 };
  for (var i = 0; i < idx.length; i++) {
    var job = readJson_('j:' + idx[i]);
    if (!job) continue;
    if (counts[job.status] === undefined) continue;
    counts[job.status]++;
  }
  var props = PropertiesService.getScriptProperties();
  var fcmToken = props.getProperty(CONFIG.FCM_TOKEN_PROP) || '';
  var saJson = props.getProperty(CONFIG.FCM_SA_PROP) || '';
  var fcmMeta = {};
  try {
    var rawMeta = props.getProperty(CONFIG.FCM_META_PROP);
    if (rawMeta) fcmMeta = JSON.parse(rawMeta);
  } catch (e) {}
  return {
    ok: true,
    service: 'coupang-mobile-bridge',
    version: 2,
    schema: '2.5',
    time: new Date().toISOString(),
    queue: counts,
    total: idx.length,
    allowed_types: ALLOWED_TYPES,
    sites: { coupang: true, naver: true, koreanair: true },
    naver_note: 'type 에 naver_* 를 쓰거나 기존 type 에 params.site="naver" 를 넣으면 폰이 네이버로 작업합니다(재배포 전에는 후자).',
    koreanair_note: 'type 에 kal_* 를 씁니다(v2.13 Apps Script 재배포 필요). 재배포 전에는 kal-status 는 health, kal-search 는 search+site=koreanair, kal-navigate 는 open+site=koreanair 로만 동작합니다.',
    fcm: {
      registered: !!fcmToken,
      token_prefix: fcmToken ? fcmToken.slice(0, 12) + '...' : null,
      sa_configured: !!saJson,
      device: fcmMeta.device || null,
      app_version: fcmMeta.app_version || null,
      updated_at: fcmMeta.updated_at || null
    },
    note: 'FCM 푸시 모드(enqueue 시 high priority data push 발송) 및 relay poll 호환'
  };
}

function registerFcm_(req) {
  var fcmToken = String(req.fcm_token || '').trim();
  if (!fcmToken) {
    return { ok: false, error: 'missing_fcm_token' };
  }
  var props = PropertiesService.getScriptProperties();
  props.setProperty(CONFIG.FCM_TOKEN_PROP, fcmToken);
  var meta = {
    device: String(req.device || 'android'),
    app_version: String(req.app_version || ''),
    updated_at: new Date().toISOString()
  };
  props.setProperty(CONFIG.FCM_META_PROP, JSON.stringify(meta));
  return {
    ok: true,
    registered: true,
    device: meta.device,
    app_version: meta.app_version,
    updated_at: meta.updated_at
  };
}

function enqueue_(req) {
  var type = String(req.type || '').toLowerCase();
  if (ALLOWED_TYPES.indexOf(type) < 0) {
    return { ok: false, error: 'bad_type', allowed: ALLOWED_TYPES };
  }
  var params = req.params || {};
  if (typeof params !== 'object') {
    return { ok: false, error: 'bad_params' };
  }
  // v2.5: 네이버 대상이면 params.site='naver' 로 통일합니다(구형 클라이언트·신형 클라이언트 공통 규칙).
  normalizeSite_(req, params);
  if (JSON.stringify(params).length > CONFIG.MAX_PARAMS_CHARS) {
    return { ok: false, error: 'params_too_large' };
  }

  var lock = LockService.getScriptLock();
  if (!lock.tryLock(10000)) return { ok: false, error: 'busy', retry: true };

  try {
    purgeLocked_();
    var seq = Number(PropertiesService.getScriptProperties().getProperty(CONFIG.SEQ_KEY) || '0') + 1;
    PropertiesService.getScriptProperties().setProperty(CONFIG.SEQ_KEY, String(seq));

    var id = 'job_' + Utilities.formatDate(new Date(), 'Asia/Seoul', 'yyyyMMdd_HHmmss') +
             '_' + padding_(seq, 4);
    var job = {
      id: id,
      seq: seq,
      type: type,
      params: params,
      status: 'pending',
      created_at: Date.now(),
      leased_until: 0,
      attempts: 0,
      result: null,
      error: null,
      finished_at: null
    };
    writeJson_('j:' + id, job);

    var idx = readJson_(CONFIG.INDEX_KEY) || [];
    idx.push(id);
    writeJson_(CONFIG.INDEX_KEY, idx);

    var fcmPush = sendFcmWake_(id, type);

    return {
      ok: true,
      status: 'QUEUED',
      job_id: id,
      type: type,
      position: idx.length,
      fcm: fcmPush,
      queued_at: new Date().toISOString()
    };
  } finally {
    lock.releaseLock();
  }
}

/* ------------------------------------------------------------------ */
/* FCM HTTP v1 발송 (Service Account RS256 JWT -> OAuth2 -> FCM)      */
/* ------------------------------------------------------------------ */

function sendFcmWake_(jobId, type) {
  try {
    var props = PropertiesService.getScriptProperties();
    var fcmToken = props.getProperty(CONFIG.FCM_TOKEN_PROP);
    var saRaw = props.getProperty(CONFIG.FCM_SA_PROP);
    if (!fcmToken) return { sent: false, reason: 'no_fcm_token' };
    if (!saRaw) return { sent: false, reason: 'no_service_account' };

    var sa = JSON.parse(saRaw);
    var accessToken = getFcmAccessToken_(sa);
    if (!accessToken) return { sent: false, reason: 'oauth_failed' };

    var endpoint = 'https://fcm.googleapis.com/v1/projects/' + sa.project_id + '/messages:send';
    var payload = {
      message: {
        token: fcmToken,
        data: {
          job_id: String(jobId),
          type: String(type),
          ts: String(Date.now())
        },
        android: {
          priority: 'high',
          ttl: '60s'
        }
      }
    };

    var res = UrlFetchApp.fetch(endpoint, {
      method: 'post',
      contentType: 'application/json',
      headers: { Authorization: 'Bearer ' + accessToken },
      payload: JSON.stringify(payload),
      muteHttpExceptions: true
    });
    var code = res.getResponseCode();
    var body = res.getContentText();
    if (code >= 200 && code < 300) {
      return { sent: true, status: code };
    }
    return { sent: false, status: code, body: body.slice(0, 300) };
  } catch (err) {
    return { sent: false, error: String(err) };
  }
}

function getFcmAccessToken_(sa) {
  var cache = CacheService.getScriptCache();
  var cached = cache.get(CONFIG.FCM_OAUTH_CACHE_KEY);
  if (cached) return cached;

  var nowSec = Math.floor(Date.now() / 1000);
  var header = base64Url_(JSON.stringify({ alg: 'RS256', typ: 'JWT' }));
  var claim = base64Url_(JSON.stringify({
    iss: sa.client_email,
    scope: 'https://www.googleapis.com/auth/firebase.messaging',
    aud: sa.token_uri || 'https://oauth2.googleapis.com/token',
    iat: nowSec,
    exp: nowSec + 3600
  }));
  var unsigned = header + '.' + claim;
  var sigBytes = Utilities.computeRsaSha256Signature(unsigned, sa.private_key);
  var jwt = unsigned + '.' + Utilities.base64EncodeWebSafe(sigBytes).replace(/=+$/, '');

  var res = UrlFetchApp.fetch(sa.token_uri || 'https://oauth2.googleapis.com/token', {
    method: 'post',
    contentType: 'application/x-www-form-urlencoded',
    payload: {
      grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
      assertion: jwt
    },
    muteHttpExceptions: true
  });
  if (res.getResponseCode() !== 200) {
    throw new Error('OAuth token error ' + res.getResponseCode() + ': ' + res.getContentText());
  }
  var parsed = JSON.parse(res.getContentText());
  var token = parsed.access_token;
  if (token) {
    cache.put(CONFIG.FCM_OAUTH_CACHE_KEY, token, 3000);
  }
  return token;
}

function base64Url_(str) {
  return Utilities.base64EncodeWebSafe(Utilities.newBlob(str).getBytes()).replace(/=+$/, '');
}

/**
 * relay가 호출. 대기 중이거나 lease가 만료된 작업 1건을 넘겨 줍니다.
 */
function poll_(req) {
  var lock = LockService.getScriptLock();
  if (!lock.tryLock(10000)) return { ok: false, error: 'busy', retry: true };

  try {
    purgeLocked_();
    var idx = readJson_(CONFIG.INDEX_KEY) || [];
    var now = Date.now();
    var picked = null;

    for (var i = 0; i < idx.length; i++) {
      var job = readJson_('j:' + idx[i]);
      if (!job) continue;
      if (job.status === 'pending') { picked = job; break; }
      if (job.status === 'leased' && Number(job.leased_until || 0) < now) { picked = job; break; }
    }

    if (!picked) {
      return { ok: true, job: null, queued: 0, server_time: new Date().toISOString() };
    }

    picked.status = 'leased';
    picked.leased_until = now + CONFIG.LEASE_MS;
    picked.attempts = Number(picked.attempts || 0) + 1;
    picked.leased_at = now;
    writeJson_('j:' + picked.id, picked);

    return {
      ok: true,
      job: {
        id: picked.id,
        type: picked.type,
        params: picked.params,
        attempts: picked.attempts,
        created_at: new Date(picked.created_at).toISOString()
      },
      server_time: new Date().toISOString()
    };
  } finally {
    lock.releaseLock();
  }
}

/**
 * relay가 결과를 올림.
 * body: {action:'complete', job_id, ok:true|false, result:{...}, error:'...'}
 */
function complete_(req) {
  var id = String(req.job_id || '');
  if (!id) return { ok: false, error: 'missing_job_id' };

  var lock = LockService.getScriptLock();
  if (!lock.tryLock(10000)) return { ok: false, error: 'busy', retry: true };

  try {
    var job = readJson_('j:' + id);
    if (!job) return { ok: false, error: 'job_not_found', job_id: id };
    if (job.status === 'done') {
      // 이미 완료된 작업: 중복 보고는 조용히 무시(멱등)
      return { ok: true, job_id: id, status: 'done', duplicate: true };
    }

    var result = req.result;
    var resultText = result === null || result === undefined ? '' : JSON.stringify(result);
    if (resultText.length > CONFIG.MAX_RESULT_CHARS) {
      result = { truncated: true, preview: resultText.slice(0, CONFIG.MAX_RESULT_CHARS) };
    }

    job.status = 'done';
    job.ok = req.ok === true;
    job.result = result === undefined ? null : result;
    job.error = req.error ? String(req.error).slice(0, 2000) : null;
    job.finished_at = Date.now();
    job.leased_until = 0;
    writeJson_('j:' + id, job);

    return { ok: true, job_id: id, status: 'done' };
  } finally {
    lock.releaseLock();
  }
}

function result_(req) {
  var id = String(req.job_id || '');
  if (!id) return { ok: false, error: 'missing_job_id' };
  var job = readJson_('j:' + id);
  if (!job) return { ok: false, error: 'job_not_found', job_id: id };
  return {
    ok: true,
    job_id: job.id,
    type: job.type,
    status: job.status,
    attempts: job.attempts,
    created_at: new Date(job.created_at).toISOString(),
    finished_at: job.finished_at ? new Date(job.finished_at).toISOString() : null,
    done: job.status === 'done',
    ok_result: job.ok === true,
    result: job.result,
    error: job.error
  };
}

/**
 * 결과가 나올 때까지 최대 timeout초(최대 25초) 기다렸다가 돌려줍니다.
 * 메이가 한 번의 curl로 결과까지 받고 싶을 때 사용합니다.
 */
function wait_(req) {
  var id = String(req.job_id || '');
  if (!id) return { ok: false, error: 'missing_job_id' };
  var timeout = Math.min(Number(req.timeout || 20), CONFIG.MAX_WAIT_SEC);
  var deadline = Date.now() + Math.max(0, timeout) * 1000;

  while (true) {
    var job = readJson_('j:' + id);
    if (!job) return { ok: false, error: 'job_not_found', job_id: id };
    if (job.status === 'done' || job.status === 'canceled') {
      return result_({ job_id: id });
    }
    if (Date.now() >= deadline) {
      var pending = result_({ job_id: id });
      pending.waited_sec = timeout;
      pending.pending = true;
      return pending;
    }
    Utilities.sleep(700);
  }
}

function cancel_(req) {
  var id = String(req.job_id || '');
  if (!id) return { ok: false, error: 'missing_job_id' };
  var job = readJson_('j:' + id);
  if (!job) return { ok: false, error: 'job_not_found', job_id: id };
  if (job.status === 'done') return { ok: false, error: 'already_done', job_id: id };
  job.status = 'canceled';
  job.finished_at = Date.now();
  writeJson_('j:' + id, job);
  return { ok: true, job_id: id, status: 'canceled' };
}

function recent_(req) {
  var limit = Math.min(Number(req.limit || 10), CONFIG.MAX_RECENT);
  var idx = readJson_(CONFIG.INDEX_KEY) || [];
  var out = [];
  for (var i = idx.length - 1; i >= 0 && out.length < limit; i--) {
    var job = readJson_('j:' + idx[i]);
    if (!job || job.status !== 'done') continue;
    out.push({
      job_id: job.id,
      type: job.type,
      ok: job.ok === true,
      finished_at: job.finished_at ? new Date(job.finished_at).toISOString() : null,
      summary: summarize_(job)
    });
  }
  return { ok: true, count: out.length, jobs: out };
}

/**
 * 만료된 작업 정리. relay가 아무것도 안 해도 저장소가 무한정 차지 않게 합니다.
 */
function purge_() {
  var lock = LockService.getScriptLock();
  if (!lock.tryLock(10000)) return { ok: false, error: 'busy', retry: true };
  try {
    var before = (readJson_(CONFIG.INDEX_KEY) || []).length;
    purgeLocked_();
    var after = (readJson_(CONFIG.INDEX_KEY) || []).length;
    return { ok: true, removed: before - after, remaining: after };
  } finally {
    lock.releaseLock();
  }
}

/* ------------------------------------------------------------------ */
/* 내부 유틸                                                           */
/* ------------------------------------------------------------------ */

function purgeLocked_() {
  var idx = readJson_(CONFIG.INDEX_KEY) || [];
  var keep = [];
  var now = Date.now();
  for (var i = 0; i < idx.length; i++) {
    var job = readJson_('j:' + idx[i]);
    if (!job) continue;
    var finished = job.status === 'done' || job.status === 'canceled';
    if (finished && now - Number(job.finished_at || job.created_at || now) > CONFIG.JOB_TTL_MS) {
      deleteJson_('j:' + job.id);
      continue;
    }
    // 아주 오래된 pending(6시간 이상)은 버립니다.
    if (job.status === 'pending' && now - Number(job.created_at || now) > 6 * 60 * 60 * 1000) {
      deleteJson_('j:' + job.id);
      continue;
    }
    keep.push(job.id);
  }
  if (keep.length !== idx.length) writeJson_(CONFIG.INDEX_KEY, keep);
}

function summarize_(job) {
  var r = job.result;
  if (!r || typeof r !== 'object') return null;
  // 앱은 결과에 type·site 를 담아 보냅니다(v2.5 부터 네이버 결과는 naver_* type).
  var kind = String(r.type || job.type || '');
  var site = String(r.site || (job.params && job.params.site) || '');
  if (site === 'naver' || String(job.type || '').indexOf('naver_') === 0) {
    site = 'naver';
  } else if (site === 'koreanair' || site === 'kal' || String(job.type || '').indexOf('kal_') === 0) {
    site = 'koreanair';
  } else {
    site = site || 'coupang';
  }
  if (kind === 'kal_status') {
    return { site: 'koreanair', logged_in: r.logged_in === true, message: r.message, member_name_masked: r.member_name_masked || null };
  }
  if (kind === 'kal_search') {
    return { site: 'koreanair', origin: r.origin, destination: r.destination, depart_date: r.depart_date, mode: r.mode, count: r.count, first: r.items && r.items.length ? r.items[0].name : (r.flights && r.flights.length ? r.flights[0].flight_no : null) };
  }
  if (kind === 'kal_mileage') {
    return { site: 'koreanair', total_mileage: r.total_mileage, tier: r.tier || null };
  }
  if (kind === 'kal_reservations') {
    return { site: 'koreanair', count: r.count, pnrs: r.pnrs_found || [] };
  }
  if (kind === 'kal_book_prepare') {
    return { site: 'koreanair', status: r.status, final_amount: r.final_amount, currency: r.currency, awaiting_confirm: !!r.awaiting_confirm };
  }
  if (kind === 'kal_issue') {
    return { site: 'koreanair', status: r.status, ticketed: !!r.ticketed, pnr: r.pnr || null, e_ticket: r.e_ticket || null, final_amount: r.final_amount, payment_clicked: !!r.payment_clicked };
  }
  if (kind === 'search' || kind === 'naver_search') {
    return { site: site, query: r.query, count: r.count, first: r.items && r.items.length ? r.items[0].name : null, blocked: !!r.blocked };
  }
  if (kind === 'product' || kind === 'naver_product') {
    return { site: site, product_id: r.product_id, name: r.name, price: r.price, sold_out: r.sold_out, blocked: !!r.blocked };
  }
  if (kind === 'cart_add' || kind === 'naver_cart_add') {
    return { site: site, product_id: r.product_id, clicked: r.clicked, confirmed: r.confirmed, login_required: r.login_required };
  }
  if (kind === 'naver_login_status') {
    return { site: 'naver', logged_in: !!r.logged_in, cookie_count: r.cookie_count, message: r.message };
  }
  if (kind === 'clear_cookies' || kind === 'clear_block_cookies' || kind === 'cookie_status') {
    return { mode: r.mode, message: r.message, remaining: r.remaining || null };
  }
  return { site: site, keys: Object.keys(r) };
}

/** Script Properties에 JSON을 저장(8KB 초과 시 청크 분할) */
function writeJson_(key, obj) {
  var props = PropertiesService.getScriptProperties();
  var text = JSON.stringify(obj);
  var parts = Math.max(1, Math.ceil(text.length / CONFIG.CHUNK));
  var oldParts = Number(props.getProperty(key + '#n') || '0');
  for (var i = 0; i < parts; i++) {
    props.setProperty(key + '#' + i, text.substring(i * CONFIG.CHUNK, (i + 1) * CONFIG.CHUNK));
  }
  for (var j = parts; j < oldParts; j++) {
    props.deleteProperty(key + '#' + j);
  }
  props.setProperty(key + '#n', String(parts));
}

function readJson_(key) {
  var props = PropertiesService.getScriptProperties();
  var parts = Number(props.getProperty(key + '#n') || '0');
  if (!parts) return null;
  var text = '';
  for (var i = 0; i < parts; i++) text += props.getProperty(key + '#' + i) || '';
  try {
    return JSON.parse(text);
  } catch (err) {
    return null;
  }
}

function deleteJson_(key) {
  var props = PropertiesService.getScriptProperties();
  var parts = Number(props.getProperty(key + '#n') || '0');
  for (var i = 0; i < parts; i++) props.deleteProperty(key + '#' + i);
  props.deleteProperty(key + '#n');
}

function padding_(n, width) {
  var s = String(n);
  while (s.length < width) s = '0' + s;
  return s;
}
