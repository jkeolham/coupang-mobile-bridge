## v2.15 — 대한항공 about:blank·403 차단 가드

2026-12-24 실측에서 드러난 대한항공 모듈의 빈 화면·차단 오보고를 고쳤습니다.

### 원인

1. `clearBeforeLoad()` 가 매 로드 전 WebView 를 `about:blank` 로 비우는데, 준비 게이트(`any`)가
   빈 화면을 즉시 통과시켜 상태·스냅샷이 빈 값으로 나갔습니다.
2. `kal_search` 가 `/booking/search` 딥링크를 직접 로드해 Akamai 403 이면 검색 폼이 렌더되지 않아
   `search_form_not_filled` 로만 보고됐습니다.
3. `kal_dom_snapshot` 은 url 이 없을 때 대한항공 페이지인지 보장하지 않고 빈 화면을 `ok=true` 로 반환했습니다.
4. `kal_navigate` 는 900ms 대기만 하고 착지 URL·403 여부를 검증하지 않았습니다.

### 수정

- 게이트는 대한항공 도메인일 때만 통과, 차단 화면은 착지로 판정해 `access_denied_403` 으로 보고
- `ensureKalPage` 가드: 상태·스냅샷 전 홈 경유로 KAL 페이지 보장, 실패 시 `page_not_loaded`/`empty_page`
- 검색은 홈 경유 후 이동, 403 시 딥링크 반복 호출 없이 차단으로 보고
- navigate 착지 검증(`current_url`, `navigation_failed`)
- 예약 없음(`no_reservations`)과 파싱 실패 구분, 회원 파싱 경고(`member_not_parsed`)·등급 표기 보강

### 검증

- 대한항공 220검사 / 쿠팡 555검사 / 네이버 206검사, 실패 0
- `assembleDebug` BUILD SUCCESSFUL, `versionCode='24' versionName='2.15'`
  (릴리즈 서명·GitHub 배포는 이 수정안에 포함되지 않음)
