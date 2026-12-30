import {readFileSync} from 'node:fs';
import vm from 'node:vm';
import {createRequire} from 'node:module';
const {create} = createRequire(import.meta.url)('../../main/resources/templates/minigame/asset-packages.js');
import assert from 'node:assert/strict';
import test from 'node:test';

const template = readFileSync(new URL('../../main/resources/templates/minigame/game-app-inline.js', import.meta.url), 'utf8')
    .replace('${targetFileName}', 'app')
    .replace('${mainClassArgs}', '');

const quiet = new Proxy({}, {get: () => () => {}});
const settle = () => new Promise(resolve => setImmediate(resolve));
async function settleAll() {for (let i = 0; i < 12; i++) await settle();}

function startAppInline({engineOutcome, assetsOutcome, gdx = true, engineError, freetypeReject = false,
    appError, mainCallbackError, splashThrow = false, packageIndex = '{}', unsupported = false,
    manualFrames = false, console = quiet} = {}) {
    const events = [];
    const loads = [];
    const modals = [];
    const restarts = [];
    const exits = [];
    const timers = [];
    const mainCalls = [];
    const rafQueue = [];
    const macroQueue = [];
    const screen = {
        start() {events.push('start');},
        setProgress(name, pct) {
            events.push(['progress', name, pct]);
            if (splashThrow && name === 'game') throw new Error('splash draw failed');
        },
        redraw() {events.push('redraw');},
        end() {events.push('end');},
    };
    const context = vm.createContext({console, Date, Promise, Error,
        requestAnimationFrame(cb) {
            events.push('raf:req');
            if (manualFrames) { rafQueue.push(cb); return rafQueue.length; }
            setImmediate(() => { events.push('raf:run'); cb(Date.now()); });
            return 1;
        },
        setTimeout(callback, delay) {
            if (delay === 0) {
                if (manualFrames) { macroQueue.push(callback); return 0; }
                setImmediate(callback);
                return 0;
            }
            timers.push({callback, delay});
            return timers.length;
        },
        clearTimeout(id) {if (id > 0 && timers[id - 1]) timers[id - 1].cleared = true;}});
    vm.runInContext('var window = globalThis;', context);
    context.require = name => {
        if (name === './asset-packages') return {create};
        if (name === './adapter.js') return {setup() {}};
        if (name === './first-screen') return screen;
        if (name === './app.js') {
            events.push('req:app');
            if (appError) throw appError;
            return {main(args, cb) {events.push('main'); mainCalls.push(args); cb(mainCallbackError);}};
        }
        throw new Error('Unexpected require: ' + name);
    };
    const outcomes = {
        engine: [...(engineOutcome ?? ['ok'])],
        assets: [...(assetsOutcome ?? ['ok'])],
    };
    const pendingLoads = {};
    context.wx = {
        createCanvas: () => ({width: 1, height: 1}),
        getFileSystemManager: () => ({readFileSync(path) {
            if (path === 'assets/asset-packages.json') return packageIndex;
            throw new Error('missing');
        }}),
        onUnhandledRejection() {},
        offUnhandledRejection() {},
        showModal: options => modals.push(options),
        restartMiniProgram: options => restarts.push(options),
        exitMiniProgram: options => exits.push(options),
        loadSubpackage(options) {
            loads.push(options.name);
            events.push('load:' + options.name);
            const outcome = (outcomes[options.name] ?? []).shift() ?? 'ok';
            let onProgress;
            const finish = () => {
                if (onProgress) onProgress({progress: 50});
                if (outcome === 'fail') {
                    options.fail({errMsg: 'network'});
                } else if (outcome !== 'hang') {
                    if (options.name === 'engine') {
                        if (engineError) context.__engineError = engineError;
                        else {
                            if (freetypeReject) context.__freetypeReady = {then: (res, rej) => rej(new Error('ft fail'))};
                            if (gdx) context.window.Gdx = {};
                        }
                    }
                    options.success();
                }
            };
            if (manualFrames) pendingLoads[options.name] = finish;
            else setImmediate(finish);
            return {onProgressUpdate(fn) {onProgress = fn;}};
        },
    };
    if (unsupported) delete context.wx.loadSubpackage;
    vm.runInContext(template, context, {filename: 'game-app-inline.js'});
    return {context, events, loads, modals, restarts, exits, timers, mainCalls, rafQueue, macroQueue, pendingLoads,
        async flushMicro() { for (let i = 0; i < 8; i++) await Promise.resolve(); },
        fireTimers() {for (const timer of timers.splice(0)) if (!timer.cleared) timer.callback();}};
}

test('app-inline returns from top-level before require(app), runs require on RAF #1, swaps splash on RAF #2 before main()', async () => {
    const game = startAppInline({manualFrames: true});
    // Top-level game.js starts splash + engine + assets and yields to RAF #1 without requiring app.js.
    assert.deepEqual(game.events, ['start', 'load:engine', 'load:assets', 'raf:req']);
    assert.equal(game.rafQueue.length, 1);
    assert.equal(game.mainCalls.length, 0);

    // Even if engine finishes early before RAF #2, main() must wait for splash presentation.
    game.pendingLoads.engine();
    await game.flushMicro();
    assert.equal(game.mainCalls.length, 0);

    // RAF #1 runs require('./app.js') in microtask (keeping Android V8 bytecode cache active) and schedules RAF #2.
    game.rafQueue.shift()(16);
    await game.flushMicro();
    assert.ok(game.events.includes('req:app'));
    assert.equal(game.rafQueue.length, 1, 'RAF #2 scheduled for clean splash swap');
    assert.equal(game.mainCalls.length, 0, 'main() still waits for RAF #2 splash swap');

    // RAF #2 draws game=100 progress and yields via macrotask so MagicBrush swaps before main().
    game.rafQueue.shift()(32);
    await game.flushMicro();
    assert.ok(game.events.some(e => Array.isArray(e) && e[0] === 'progress' && e[1] === 'game' && e[2] === 100));
    assert.equal(game.macroQueue.length, 1);
    assert.equal(game.mainCalls.length, 0, 'main() waits for post-RAF macrotask');

    // Post-RAF macrotask releases main() while assets is still pending.
    game.macroQueue.shift()();
    await game.flushMicro();
    assert.equal(game.mainCalls.length, 1);
    assert.ok(!game.events.includes('end'), 'splash stays active until assets mounts');

    // Assets finishes -> redraw, end, release app gate.
    let gateResolved = false;
    game.context.__miniGameAssetsReady.then(() => { gateResolved = true; });
    game.pendingLoads.assets();
    await game.flushMicro();
    assert.equal(gateResolved, true);
    assert.deepEqual(game.events.slice(-2), ['redraw', 'end']);
});

test('app-inline retries failed engine and assets subpackages in place and releases gate after recovery', async () => {
    const game = startAppInline({engineOutcome: ['fail', 'ok'], assetsOutcome: ['fail', 'ok']});
    await settleAll();
    assert.equal(game.mainCalls.length, 0);
    assert.equal(game.modals.length, 1, 'both subpackage failures share one retry dialog');
    game.modals[0].complete({confirm: true});
    await settleAll();
    assert.equal(game.loads.filter(n => n === 'engine').length, 2);
    assert.equal(game.loads.filter(n => n === 'assets').length, 2);
    assert.equal(game.mainCalls.length, 1);
    assert.deepEqual(game.events.slice(-2), ['redraw', 'end']);
});

test('app-inline fails startup cleanly on engine error, freetype rejection, app error, main error, or unsupported host', async () => {
    for (const opts of [
        {engineError: new Error('wasm load error')},
        {freetypeReject: true},
        {appError: new Error('syntax error')},
        {mainCallbackError: new Error('main boom')},
    ]) {
        const game = startAppInline(opts);
        await settleAll();
        assert.equal(game.modals.length, 1);
        game.modals[0].complete({confirm: true});
        assert.equal(game.restarts.length, 1);
    }

    const unsupported = startAppInline({unsupported: true});
    await settleAll();
    assert.equal(unsupported.modals.length, 1);
    unsupported.modals[0].complete({confirm: true});
    assert.equal(unsupported.exits.length, 1);
});

test('app-inline still completes startup when splash frame draw throws', async () => {
    const game = startAppInline({splashThrow: true});
    await settleAll();
    assert.equal(game.mainCalls.length, 1);
    assert.equal(game.modals.length, 0);
    assert.deepEqual(game.events.slice(-2), ['redraw', 'end']);
});

test('app-inline successful startup logs nothing', async () => {
    const logs = [];
    const spyConsole = new Proxy({}, {
        get: (_, level) => (...args) => logs.push([level, ...args]),
    });
    const game = startAppInline({console: spyConsole});
    await settleAll();
    assert.equal(game.mainCalls.length, 1);
    assert.equal(game.modals.length, 0);
    assert.deepEqual(logs, []);
});

test('app-inline watchdog timeout, invalid asset-packages.json, and pre-RAF#1 fatal error end cleanly', async () => {
    // Watchdog fires when engine never completes.
    const stalled = startAppInline({engineOutcome: ['hang']});
    await settleAll();
    assert.equal(stalled.mainCalls.length, 0);
    assert.equal(stalled.modals.length, 0);
    stalled.fireTimers();
    assert.equal(stalled.modals.length, 1);
    stalled.modals[0].complete({confirm: true});
    assert.equal(stalled.restarts.length, 1);

    // Corrupt asset-packages.json rejects assetsReadyPromise and surfaces restart dialog without unhandled rejection.
    const corrupt = startAppInline({packageIndex: '{broken'});
    await settleAll();
    assert.equal(corrupt.modals.length, 1);
    corrupt.modals[0].complete({confirm: true});
    assert.equal(corrupt.restarts.length, 1);

    // Fatal engine script error arriving before RAF #1 aborts before requiring app.js.
    const earlyFail = startAppInline({manualFrames: true, engineError: new Error('early engine fail')});
    earlyFail.pendingLoads.engine();
    await earlyFail.flushMicro();
    assert.equal(earlyFail.modals.length, 1);
    earlyFail.rafQueue.shift()(16);
    await earlyFail.flushMicro();
    assert.ok(!earlyFail.events.includes('req:app'), 'aborted startup must not require app.js');
    assert.equal(earlyFail.mainCalls.length, 0);
});
