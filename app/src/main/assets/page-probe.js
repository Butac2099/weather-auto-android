((action = "observe") => {
    const normalize = value => String(value || "").replace(/\s+/g, " ").trim().toLowerCase();
    const shown = element => {
        if (!element || element.hidden || element.closest('[hidden],[aria-hidden="true"]')) return false;
        const style = getComputedStyle(element);
        return style.visibility === "visible" && style.display !== "none" && element.getClientRects().length > 0;
    };
    const exact = (element, words) => words.includes(normalize(element.innerText || element.value));
    const buttons = [...document.querySelectorAll('button,[role="button"],input[type="button"],input[type="submit"]')]
        .filter(shown);
    const question = text => /(?:опрос|(?:совпада|подтвер|соответств|правильн|верн).{0,85}(?:погод|прогноз)|(?:погод|прогноз).{0,85}(?:совпада|подтвер|соответств|правильн|верн)|как.{0,30}погод)/i.test(text);
    const context = element => {
        for (let box = element.parentElement, depth = 0; box && box !== document.body && depth < 6; box = box.parentElement, depth++) {
            const text = normalize(box.innerText);
            if (text.length <= 1200 && (question(text) || box.matches('[data-weather-poll],[data-testid*="weather-poll"]'))) return box;
        }
        return null;
    };
    const found = buttons.some(yes => {
        if (!exact(yes, ["да"])) return false;
        const box = context(yes);
        return box && buttons.some(no => box.contains(no) && exact(no, ["нет"]));
    });
    const textElements = [...document.querySelectorAll('h1,h2,p,span,div,[role="alert"],[role="status"]')];
    const thanks = textElements.some(element =>
        element.childElementCount === 0 && exact(element, ["спасибо!", "спасибо"]) && shown(element) && context(element)
    );
    const message = [...document.querySelectorAll('title,h1,h2,[role="alert"]')]
        .filter(element => element.tagName === "TITLE" || shown(element))
        .map(element => normalize(element.textContent)).join(" ");
    const captcha = /(?:капча|не робот|проверка безопасности|verify (?:that )?you are human|captcha)/i.test(message) ||
        [...document.querySelectorAll('iframe[src*="captcha"],form[action*="captcha"],input[name="rep"]')].some(shown);
    const access = /(?:доступ (?:ограничен|запрещ[её]н)|слишком много запросов|access denied|too many requests)/i.test(message);
    const auth = /(?:войдите.{0,30}(?:продолж|аккаунт)|необходимо (?:войти|авторизоваться)|sign in to continue)/i.test(message);
    const guard = captcha ? "CAPTCHA" : access ? "RESTRICTED" : auth ? "AUTH" : null;
    const weather = location.protocol === "https:" && !location.port &&
        (/^(pogoda|weather)\.yandex\.ru$/.test(location.hostname) ||
         /^(www\.)?yandex\.(ru|com)$/.test(location.hostname) && /^\/(pogoda|weather)(\/|$)/.test(location.pathname));
    const loginForm = !!document.querySelector('input[type="password"],input[autocomplete="one-time-code"],form[action*="passport"]');
    const safe = !guard && weather && document.readyState === "complete" && !loginForm;
    const enabled = button => !button.matches(':disabled,[aria-disabled="true"]') &&
        getComputedStyle(button).pointerEvents !== "none" && getComputedStyle(button).opacity !== "0";
    // Only positive forecast comparison questions can use a user's observation.
    const candidates = buttons.filter(yes => {
        if (!exact(yes, ["да"]) || !enabled(yes)) return false;
        const box = context(yes);
        if (!box || !buttons.some(no => box.contains(no) && exact(no, ["нет"]))) return false;
        const questionText = normalize(box.innerText).replace(/\s*да\s*нет\s*$/, "").trim();
        return /^(совпадает ли погода с прогнозом|погода совпадает с прогнозом|прогноз (погоды )?верный|погода соответствует прогнозу)\s*\?$/.test(questionText);
    });
    const target = candidates.length === 1 ? candidates[0] : null;
    const box = target && context(target);
    const available = safe && !thanks && !document.__weatherAnswered;
    const eligible = available && !!target;
    // Keep the observed forecast inside this document, never in the journal.
    const forecasts = [...document.querySelectorAll('[data-testid="weather-now"],.fact__temp-wrap,.weather-now')].filter(shown);
    const forecast = forecasts.length === 1 && normalize(forecasts[0].innerText);
    const canObserve = available && !found && !!forecast;
    const observation = document.__weatherObservation;
    const matches = observation && observation.path === location.pathname && !!forecast &&
        observation.node === forecasts[0] && observation.text === forecast;
    if (action !== "observe") {
        const reply = action => ({action, guard});
        if (!safe || document.visibilityState !== "visible" || !document.hasFocus()) return reply("skipped");
        if (action === "attest" && canObserve) {
            document.__weatherObservation = {node: forecasts[0], text: forecast, path: location.pathname};
            return reply("armed");
        }
        if ((action === "confirm" || (action === "auto" && matches)) && eligible && document.__weatherCandidate === target &&
            document.__weatherQuestion === normalize(box.innerText) && document.__weatherURL === location.pathname) {
            document.__weatherAnswered = box;
            target.click();
            return reply("clicked");
        }
        if (action === "result") {
            const answered = document.__weatherAnswered;
            return reply(answered && answered.isConnected && textElements.some(element =>
                answered.contains(element) && shown(element) && exact(element, ["спасибо!"])) ? "confirmed" : "pending");
        }
        const siteStatus = () => [...document.querySelectorAll('[role="status"],[role="alert"],[data-testid*="geolocation"]')]
            .filter(shown).map(element => normalize(element.innerText)).join(" ");
        if (action === "locate" && !document.__weatherLocated) {
            const matches = buttons.filter(button => enabled(button) &&
                [button.innerText, button.title, button.getAttribute("aria-label")].some(label =>
                    /^(определить (мо[её] )?местоположение|мо[её] местоположение|определить геопозицию|найти меня|use my location)$/.test(normalize(label))));
            if (matches.length !== 1) return reply("skipped");
            document.__weatherLocated = true;
            document.__weatherOldStatus = siteStatus();
            matches[0].click();
            return reply("clicked");
        }
        if (action === "locationResult") {
            const status = siteStatus();
            if (status !== document.__weatherOldStatus) {
                if (/не удалось определить|местоположение недоступно|доступ к геолокации запрещ/.test(status)) return reply("failed");
                if (/местоположение определено|геопозиция определена/.test(status)) return reply("located");
            }
            return reply("pending");
        }
        return reply("skipped");
    }
    if (weather) {
        document.__weatherCandidate = eligible ? target : null;
        document.__weatherQuestion = eligible ? normalize(box.innerText) : null;
        document.__weatherURL = location.pathname;
    }
    return {
        poll: found ? "FOUND" : thanks ? "THANKS" : "ABSENT",
        ready: document.readyState === "complete",
        visible: document.visibilityState === "visible",
        focused: document.hasFocus(),
        eligible, canObserve, matches: !!matches, guard: guard || (loginForm ? "AUTH" : null)
    };
})()
