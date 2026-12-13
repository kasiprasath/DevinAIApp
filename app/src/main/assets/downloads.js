(() => {
    const bridge = window.DevinDownloads;
    if (window !== window.top || !bridge || bridge.onmessage) return;

    // Wait for each native write before sending more data across the WebView bridge.
    const chunkSize = 32 * 1024;
    const pendingReplies = new Map();
    bridge.onmessage = ({ data }) => {
        const [id, status] = data.split(":");
        const resolve = pendingReplies.get(id);
        pendingReplies.delete(id);
        resolve?.(status === "ok");
    };

    async function send(id, action, fields = {}) {
        const accepted = await new Promise(resolve => {
            pendingReplies.set(id, resolve);
            bridge.postMessage(JSON.stringify({ id, action, ...fields }));
        });
        if (!accepted) throw new Error("Android could not save the download");
    }

    async function save(url, name) {
        const id = Array.from(crypto.getRandomValues(new Uint32Array(4))).join("-");
        let reader;
        try {
            // Fetch before the first await so the page can revoke its blob URL after click().
            const response = await fetch(url);
            if (!response.ok || !response.body) throw new Error("Download could not be read");
            reader = response.body.getReader();
            await send(id, "start", { name, mimeType: response.headers.get("Content-Type") || "" });
            for (;;) {
                const { value, done } = await reader.read();
                if (done) break;
                for (let offset = 0; offset < value.length; offset += chunkSize) {
                    const bytes = value.subarray(offset, offset + chunkSize);
                    await send(id, "write", { chunk: btoa(String.fromCharCode.apply(null, bytes)) });
                }
            }
            await send(id, "finish");
        } catch (_) {
            bridge.postMessage(JSON.stringify({ id, action: "abort" }));
            if (reader) await reader.cancel().catch(() => {});
        }
    }

    window.addEventListener("click", event => {
        if (event.defaultPrevented) return;
        const anchor = event.composedPath().find(node =>
            node instanceof HTMLAnchorElement && node.hasAttribute("download") && node.href
        );
        if (!anchor) return;

        const url = new URL(anchor.href);
        if (url.protocol === "blob:" || url.protocol === "data:") {
            event.preventDefault();
            void save(url.href, anchor.download);
        } else if (url.origin === "https://files.devinusercontent.com") {
            event.preventDefault();
            bridge.postMessage(JSON.stringify({
                id: "https", action: "https", url: url.href, name: anchor.download
            }));
        }
    }, true);
})();
