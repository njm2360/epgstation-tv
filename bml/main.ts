// データ放送の画面。BmlView.ktのWebViewで動作する
import { type AribKeyCode, BMLBrowser } from "web-bml";
import { decodeTS } from "web-bml/ts";

/** BmlView.ktのBridge */
declare const app: {
    /** 画面に対する割合。データ放送の画面が出ていない場合は全画面 */
    onVideo(left: number, top: number, right: number, bottom: number): void;
    onReceiving(receiving: boolean): void;
    onInput(number: boolean, value: string): void;
    onError(message: string): void;
    /** データ放送が無いか、画面が出ない */
    onUnavailable(): void;
    tune(networkId: number, serviceId: number): void;
};

// 受信機に設定した郵便番号。放送局の文書が読む
const ZIP_KEY = "nvram_prefix=receiverinfo%2Fzipcode";
const zip = new URLSearchParams(location.search).get("zip");
if (zip) localStorage.setItem(ZIP_KEY, btoa(zip));
else localStorage.removeItem(ZIP_KEY);

/** dボタンで最初の画面が出るまでtrue */
let opening = true;
let receiving = false;
/** 文書の読み込み中と、別の文書への切り替え中はtrue */
let loading = true;

let submitInput: ((value: string) => void) | undefined;

const browser = new BMLBrowser({
    containerElement: document.getElementById("content")!,
    mediaElement: document.getElementById("video")!,
    videoPlaneModeEnabled: true,
    indicator: {
        setUrl(_url, value) {
            loading = value;
        },
        setReceivingStatus(value) {
            receiving = value;
            app.onReceiving(receiving || opening);
        },
        setNetworkingGetStatus() {},
        setNetworkingPostStatus() {},
        setEventName() {},
    },
    fonts: {
        roundGothic: { source: "url(KosugiMaru-Regular.woff2)" },
        boldRoundGothic: { source: "url(KosugiMaru-Bold.woff2)" },
        squareGothic: { source: "url(Kosugi-Regular.woff2)" },
    },
    epg: {
        tune(networkId, _transportStreamId, serviceId) {
            app.tune(networkId, serviceId);
            return true;
        },
    },
    inputApplication: {
        launch({ characterType, allowedCharacters, maxLength, value, callback }) {
            submitInput = (text) => {
                callback([...text].filter((c) => allowedCharacters?.includes(c) ?? true).slice(0, maxLength).join(""));
            };
            app.onInput(characterType === "number", value);
        },
        cancel() {
            submitInput = undefined;
        },
    },
    showErrorMessage: (title, message) => app.onError(`${title}\n${message}`),
    log: { level: "error" },
});

// 画面を出していない文書は、invisibleにするか、映像を全画面に置く
let invisible = true;
let video = { left: 0, top: 0, right: 1, bottom: 1 };
const isShown = () => !invisible && (video.right - video.left < 1 || video.bottom - video.top < 1);
const updateVideo = () => (invisible ? app.onVideo(0, 0, 1, 1) : app.onVideo(video.left, video.top, video.right, video.bottom));
browser.addEventListener("invisible", (event) => {
    invisible = event.detail;
    updateVideo();
});
browser.addEventListener("videochanged", (event) => {
    const { left, top, right, bottom } = event.detail.boundingRect;
    video = { left: left / innerWidth, top: top / innerHeight, right: right / innerWidth, bottom: bottom / innerHeight };
    updateVideo();
});

Object.assign(window, {
    press(key: AribKeyCode) {
        // 最初の画面が出るまではopenerがdボタンを押す
        if (opening) return;
        browser.content.processKeyDown(key);
        browser.content.processKeyUp(key);
    },
    submitInput(value: string) {
        submitInput?.(value);
        submitInput = undefined;
    },
});

// 起動直後の文書は画面を出さずにdボタンを待つ
// dボタンの受け付けを始めた後も、準備が終わるまでは応じない文書があるので、画面が出るまで押し直す
const RETRY_MS = 3000;
// 初めて表示する受信機では、保存領域の準備を1分待ってから始める放送局がある
const TIMEOUT_MS = 120_000;
let pressedAt = -Infinity;
const acceptsDataButton = () =>
    browser["documentElement"].querySelector('beitem[type="DataButtonPressed"][subscribe="subscribe"]') != null;
const opener = setInterval(() => {
    const now = performance.now();
    if (isShown()) {
        opening = false;
        clearInterval(opener);
        app.onReceiving(receiving);
    } else if (now > TIMEOUT_MS) {
        clearInterval(opener);
        app.onUnavailable();
    } else if (!loading && acceptsDataButton() && now > pressedAt + RETRY_MS) {
        pressedAt = now;
        browser.content.processKeyDown(20 satisfies AribKeyCode.DataButton);
    }
}, 200);

const ts = decodeTS({ sendCallback: (message) => browser.emitMessage(message) });
fetch("ts").then(async (response) => {
    for await (const chunk of response.body as unknown as AsyncIterable<Uint8Array>) ts.push(chunk);
});
