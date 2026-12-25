(source, callTool, resolve, reject) => {
    const tools = Object.freeze({
        call: (name, args = {}) => callTool(name, args)
    });
    const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
    Promise.resolve(new AsyncFunction("tools", source)(tools)).then(resolve, reject);
}
