(() => {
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
    return {
        poll: found ? "FOUND" : thanks ? "THANKS" : "ABSENT",
        ready: document.readyState === "complete",
        visible: document.visibilityState === "visible",
        focused: document.hasFocus(),
        guard: captcha ? "CAPTCHA" : access ? "RESTRICTED" : auth ? "AUTH" : null
    };
})()
