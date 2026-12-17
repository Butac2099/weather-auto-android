((action = "observe") => {
    const normalize = value => String(value || "").replace(/\s+/g, " ").trim().toLowerCase();
    const shown = element => {
        if (!element || element.hidden || element.closest('[hidden],[aria-hidden="true"]')) return false;
        const style = getComputedStyle(element);
        return style.visibility === "visible" && style.display !== "none" && element.getClientRects().length > 0;
    };
    const exact = (element, words) => words.includes(normalize(element.innerText || element.value || element.getAttribute("aria-label")));
    const controlSelector = 'button,[role="button"],a[href],[class*="VoteButton"],[role="radio"],[tabindex="0"][aria-label],input[type="button"],input[type="submit"]';
    const buttons = [...document.querySelectorAll(controlSelector)].filter(shown);
    const conditions = /^(пасмурно|ясно|облачно|малооблачно|переменная облачность|туман|морось|(?:слабый |сильный |небольшой )?(?:снег|дождь)|снег с дожд[её]м|ливень|гроза)$/;
    const question = /^(совпадает ли погода с прогнозом|погода совпадает с прогнозом|прогноз (погоды )?верный|погода соответствует прогнозу)\s*\?$/;
    const scope = '[data-weather-poll],[data-testid*="weather-poll"]';
    const nowSelector = '[data-testid="weather-now"],.weather-now,.fact,.fact__temp-wrap,[class*="CurrentWeather_"],[class*="Fact_"],[class*="WeatherNow"]';
    const textElements = [...document.querySelectorAll('h1,h2,p,span,div,a,section,[role="alert"],[role="status"]')].filter(node => node.childElementCount === 0);
    for (const node of textElements) {
        if (!["да", "нет"].includes(normalize(node.textContent)) || node.closest(controlSelector)) continue;
        if (shown(node) && (node.onclick || getComputedStyle(node).cursor === "pointer")) buttons.push(node);
    }
    const surveyQuestion = /^(?:как(?:ая)? .{0,30}погод[аы]|.{0,50}(?:погода|прогноз) (?:верн[аы]?|совпадает|соответствует).{0,20})\?$/;
    const yesButtons = buttons.filter(node => exact(node, ["да"]));
    const noButtons = buttons.filter(node => exact(node, ["нет"]));
    const pairs = [];
    const excluded = 'dialog,[role="dialog"],[role="alertdialog"],nav,footer,aside,form';
    // Inspect the prompt next to the answer branch, nearest first. Never flatten
    // a card with unrelated links, questions and controls into a single prompt.
    const promptKind = value => {
        const label = normalize(value).replace(/^[+−-]?\d{1,2}\s*°\s*/, "");
        if (question.test(label) || conditions.test(label)) return "WEATHER";
        if (/подпис|уведомлен/.test(label)) return "OTHER_QUESTION_SUBSCRIPTION";
        if (/удалить|согласны|разрешить|полезен|оцените/.test(label)) return "OTHER_QUESTION_ACTION";
        if (surveyQuestion.test(label)) return "WEATHER";
        if (/[?？]/.test(label)) return "OTHER_QUESTION_MARK";
        return null;
    };
    const localPrompt = (box, yes, no) => {
        const children = [...box.childNodes];
        const yesIndex = children.findIndex(node => node.contains(yes));
        const noIndex = children.findIndex(node => node.contains(no));
        const first = Math.min(yesIndex, noIndex);
        const last = Math.max(yesIndex, noIndex);
        const classify = node => {
            if (node.nodeType === Node.TEXT_NODE) return promptKind(node.textContent);
            if (node.nodeType !== Node.ELEMENT_NODE || !shown(node) ||
                node.matches(excluded + "," + controlSelector) || node.querySelector(controlSelector)) return null;
            // A nested label may have a temperature or other lines of its own.
            for (const line of node.innerText.split("\n").reverse()) {
                const kind = promptKind(line);
                if (kind) return kind;
            }
            return null;
        };
        for (const node of children.slice(first + 1, last)) {
            const kind = classify(node);
            if (kind) return kind;
        }
        for (const node of children.slice(0, first).reverse()) {
            const kind = classify(node);
            if (kind) return kind;
        }
        // Check reversed layouts only when no preceding prompt was found.
        for (const node of children.slice(last + 1)) {
            const kind = classify(node);
            if (kind) return kind;
        }
        return null;
    };
    let rejection = "NO_COMMON_PARENT";
    for (const yes of yesButtons) {
        if (yes.closest(excluded)) {
            rejection = "OUTSIDE_CONTENT";
            continue;
        }
        for (let box = yes.parentElement; box && box !== document.body; box = box.parentElement) {
            const no = noButtons.filter(node => box.contains(node));
            if (!no.length) continue;
            if (no.length !== 1 || yesButtons.filter(node => box.contains(node)).length !== 1) {
                rejection = "MULTIPLE_CONTROLS";
                break;
            }
            if (no[0].closest(excluded)) {
                rejection = "OUTSIDE_CONTENT";
                break;
            }
            if (box.matches('main,[role="main"]') ||
                (box.matches("article") && !box.matches(scope + "," + nowSelector))) {
                rejection = "CONTAINER_TOO_BROAD";
                break;
            }
            const kind = localPrompt(box, yes, no[0]);
            if (kind && kind !== "WEATHER") {
                rejection = kind;
                break;
            }
            if (kind === "WEATHER" || box.matches(scope)) {
                pairs.push({yes, no: no[0], box});
                break;
            }
            rejection = "NO_WEATHER_LABEL";
        }
    }
    const pair = pairs.length === 1 ? pairs[0] : null;
    const found = !!pair;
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
    // Scope acknowledgements to a poll or the current conditions, never the whole page.
    const blocks = [...document.querySelectorAll(nowSelector)].filter(shown);
    // Fallback for hashed site classes: find a compact current condition next to a temperature.
    if (!blocks.length) {
        for (const label of textElements.filter(node => conditions.test(normalize(node.textContent)) && shown(node))) {
            if (label.closest('aside,nav,footer,dialog,[role="dialog"],[class*="Forecast"]')) continue;
            for (let node = label.parentElement, i = 0; node && node !== document.body && i < 4; node = node.parentElement, i++) {
                const text = normalize(node.innerText);
                if (text.length > 450) break;
                if (/[+−-]?\d{1,2}\s*°/.test(text)) {
                    if (!blocks.includes(node)) blocks.push(node);
                    break;
                }
            }
        }
    }
    const roots = blocks.filter(node => !blocks.some(other => other !== node && other.contains(node)));
    const block = roots.length === 1 ? roots[0] : null;
    const acknowledgements = textElements.filter(element => exact(element, ["спасибо!", "спасибо"]) && shown(element));
    const thanks = acknowledgements.find(element => element.closest(scope) || block?.contains(element) ||
        conditions.test(normalize(element.parentElement?.innerText).replace(/\s*спасибо!?$/, "")));
    const diagnostic = pairs.length > 1 ? "AMBIGUOUS_POLL" : !found && yesButtons.length && noButtons.length ?
        "UNRELATED_PAIR" : !found && (yesButtons.length || noButtons.length) ? "INCOMPLETE_PAIR" :
        !found && !thanks && !block ? "BLOCK_MISSING" : null;
    const sample = {
        poll: found ? "FOUND" : thanks ? "THANKS" : "ABSENT", diagnostic,
        ready: document.readyState === "complete",
        visible: document.visibilityState === "visible", focused: document.hasFocus(),
        guard: guard || (loginForm ? "AUTH" : null), action: "skipped"
    };
    if (weather && !loginForm && !guard) {
        // No markup, attributes or page text cross this boundary. Unknown CSS classes
        // get local ordinal aliases so identical wrappers remain recognizable.
        const aliases = new Map();
        const describe = node => {
            if (!node) return "";
            const tag = /^(DIV|SPAN|BUTTON|A|SECTION|P|ARTICLE|UL|LI|LABEL|HEADER|MAIN)$/.test(node.tagName)
                ? node.tagName : "OTHER";
            const classes = Array.from(node.classList).slice(0, 3).map(name => {
                if (/^(weather-now|fact|fact__temp-wrap|button|poll|vote|answers|controls|weather-poll)$/.test(name)) return name;
                if (!aliases.has(name)) aliases.set(name, "c" + aliases.size);
                return aliases.get(name);
            });
            return [tag, ...classes].join(".");
        };
        const path = node => {
            const parts = [];
            for (let el = node; el && el !== document.body && parts.length < 14; el = el.parentElement) {
                parts.push(describe(el));
                if (el === pair?.box) break;
            }
            return parts.join(">");
        };
        const yes = pair?.yes || yesButtons[0], no = pair?.no || noButtons[0];
        Object.assign(sample, {
            domState: document.readyState, yesCount: yesButtons.length, noCount: noButtons.length,
            yesParent: describe(yes?.parentElement), noParent: describe(no?.parentElement),
            outline: [path(yes), path(no)].join("|"),
            rejected: found ? "" : diagnostic === "UNRELATED_PAIR" ? rejection :
                diagnostic || (thanks ? "PREVIOUS" : "NO_CONTROLS")
        });
    }
    if (!safe || action === "observe") return sample;

    const single = (root, selector) => {
        const nodes = [...(root?.querySelectorAll(selector) || [])].filter(shown);
        return nodes.length === 1 ? nodes[0] : null;
    };
    const status = [...document.querySelectorAll('[role="status"],[role="alert"],[data-testid*="geolocation"]')]
        .filter(shown).map(element => normalize(element.innerText)).join(" ");
    const place = single(document, '[data-testid="location-name"],.header-title__title,[class*="LocationName"]') ||
        single(document, '[role="search"] input,header input[type="search"]');
    const placeName = normalize(place?.innerText || place?.value);
    const loading = !!block?.closest('[aria-busy="true"]') ||
        !!block?.querySelector('[aria-busy="true"],[data-loading="true"],[role="progressbar"]');
    // Return only a change marker for the site location and weather text.
    const marker = value => {
        let hash = 0;
        for (const ch of value) hash = (Math.imul(hash, 31) + ch.charCodeAt(0)) | 0;
        return value ? String(hash) : "";
    };
    const region = marker(placeName);
    const forecast = marker(normalize(normalize(block?.innerText).replace(/спасибо!|да\s*нет/g, "")));
    const refreshed = !!block && !!document.__weatherBaseline && document.__weatherBaseline !== block;
    const siteLocated = /местоположение определено|геопозиция определена/.test(status);
    const siteFailed = /не удалось определить|местоположение недоступно|доступ к геолокации запрещ/.test(status);
    const stable = !loading && (found || !!forecast);
    const box = pair?.box || thanks?.closest(scope);
    const target = pair?.yes;
    const id = box?.closest("[data-poll-id]")?.dataset.pollId || box?.dataset.surveyId ||
        box?.dataset.questionId || box?.dataset.voteId || target?.dataset.pollId;
    const pollId = /^[a-zA-Z0-9._:-]{1,128}$/.test(id || "") ? id : null;
    const eligible = !!target && enabled(target) && !document.__weatherAnswered;
    Object.assign(sample, {stable, refreshed, region, forecast, siteLocated, siteFailed, eligible, pollId});
    if (action === "locate" && !found && !document.__weatherLocated) {
        const matches = buttons.filter(button => enabled(button) && (
            [button.innerText, button.title, button.getAttribute("aria-label"), button.querySelector("svg title")?.textContent]
                .some(label => /^(определить (мо[её] )?(местоположение|геопозицию|местоположение автоматически)|мо[её] местоположение|найти меня|где я\??|use my location)$/.test(normalize(label))) ||
            (button.closest('header,[role="search"],form') && button.matches(
                '[data-testid="geolocation"],[data-testid="locate-me"],[data-testid="geolocation-button"],.search__geolocate,[class*="Geolocation"],[class*="geolocate"]'
            )) ||
            (button.closest('[role="search"],header') && !!button.querySelector(
                'svg use[href*="geolocation" i],svg use[href*="locate-me" i],svg[data-icon="location"]'
            ))
        ));
        if (matches.length === 1) {
            document.__weatherLocated = true;
            document.__weatherBaseline = block;
            matches[0].click();
            sample.action = "clicked";
        }
    }
    if (action === "auto" && eligible) {
        document.__weatherAnswered = {box, hadThanks: acknowledgements.some(node => box.contains(node))};
        target.click();
        sample.action = "clicked";
    }
    if (action === "result") {
        const answered = document.__weatherAnswered;
        sample.action = answered?.box.isConnected && !answered.hadThanks && !found && acknowledgements.some(element =>
            answered.box.contains(element) && exact(element, ["спасибо!"])) ? "confirmed" : "pending";
    }
    return sample;
})()
