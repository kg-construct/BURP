import * as assert from 'assert';
import * as vscode from 'vscode';
import originalPostHog from 'posthog-js';
import {RmlDevClient} from '../client';
import {RmlEvalInlayHintsProvider} from '../evalInlayHintsProvider';
import {TelemetryService, telemetry} from '../telemetry';

suite('TelemetryService & Study Pseudo Tests', () => {
    let originalInit: typeof originalPostHog.init;
    let originalCapture: typeof originalPostHog.capture;
    let originalIdentify: typeof originalPostHog.identify;
    let originalOptOutCapturing: typeof originalPostHog.opt_out_capturing;
    let originalOptInCapturing: typeof originalPostHog.opt_in_capturing;

    let initCalls: Array<{token: string; config: Record<string, any> | undefined}>;
    let captureCalls: Array<{event: string; properties: Record<string, any> | undefined}>;
    let identifiedCalls: Array<{distinctId: string; properties: Record<string, any> | undefined}>;
    let optOutCalls: number;
    let optInCalls: number;

    let previousTelemetrySetting: 'unspecified' | 'enabled' | 'disabled' | undefined;
    let createdSubscriptions: vscode.Disposable[][];

    function createMockContext(
        version: string | null = '0.0.4',
        extensionMode: vscode.ExtensionMode = vscode.ExtensionMode.Production
    ): vscode.ExtensionContext {
        const state = new Map<string, unknown>();
        const subscriptions: vscode.Disposable[] = [];
        createdSubscriptions.push(subscriptions);
        return {
            extensionMode,
            subscriptions,
            extension: version !== null ? {packageJSON: {version}} : undefined,
            globalState: {
                get: <T>(key: string) => state.get(key) as T | undefined,
                update: async (key: string, value: unknown) => {
                    state.set(key, value);
                }
            }
        } as unknown as vscode.ExtensionContext;
    }

    setup(async () => {
        initCalls = [];
        captureCalls = [];
        identifiedCalls = [];
        optOutCalls = 0;
        optInCalls = 0;
        createdSubscriptions = [];

        originalInit = originalPostHog.init;
        originalCapture = originalPostHog.capture;
        originalIdentify = originalPostHog.identify;
        originalOptOutCapturing = originalPostHog.opt_out_capturing;
        originalOptInCapturing = originalPostHog.opt_in_capturing;

        originalPostHog.init = ((token: string, config?: Record<string, any>) => {
            initCalls.push({token, config});
        }) as typeof originalPostHog.init;

        originalPostHog.capture = ((event: string, properties?: Record<string, any>) => {
            captureCalls.push({event, properties: properties ?? undefined});
        }) as typeof originalPostHog.capture;

        originalPostHog.identify = ((distinctId: string, properties?: Record<string, any>) => {
            identifiedCalls.push({distinctId, properties});
        }) as typeof originalPostHog.identify;

        originalPostHog.opt_out_capturing = (() => {
            optOutCalls++;
        }) as typeof originalPostHog.opt_out_capturing;

        originalPostHog.opt_in_capturing = (() => {
            optInCalls++;
        }) as typeof originalPostHog.opt_in_capturing;

        const config = vscode.workspace.getConfiguration('rml');
        previousTelemetrySetting = config.get<'unspecified' | 'enabled' | 'disabled'>('telemetry.enabled');
    });

    teardown(async () => {
        for (const subscriptions of createdSubscriptions) {
            for (const sub of subscriptions) {
                sub.dispose();
            }
        }
        originalPostHog.init = originalInit;
        originalPostHog.capture = originalCapture;
        originalPostHog.identify = originalIdentify;
        originalPostHog.opt_out_capturing = originalOptOutCapturing;
        originalPostHog.opt_in_capturing = originalOptInCapturing;
        telemetry.setTestMode(true);

        const config = vscode.workspace.getConfiguration('rml');
        await config.update('telemetry.enabled', previousTelemetrySetting, vscode.ConfigurationTarget.Global);
    });

    test('rml.setStudyPseudo command is registered', async () => {
        const commands = await vscode.commands.getCommands(true);
        assert.ok(commands.includes('rml.setStudyPseudo'), 'Expected rml.setStudyPseudo command to be registered');
    });

    test('setStudyPseudo calls identify with trimmed study_pseudo and machine distinct_id when enabled', async () => {
        const config = vscode.workspace.getConfiguration('rml');
        await config.update('telemetry.enabled', 'enabled', vscode.ConfigurationTarget.Global);

        const service = new TelemetryService();
        service.setTestMode(false);
        service.setStudyPseudo('  P01  ');

        assert.strictEqual(identifiedCalls.length, 1);
        assert.strictEqual(identifiedCalls[0].distinctId, service.getDistinctId());
        assert.deepStrictEqual(identifiedCalls[0].properties, {study_pseudo: 'P01'});
    });

    test('setStudyPseudo ignores empty/whitespace strings and disabled telemetry', async () => {
        const config = vscode.workspace.getConfiguration('rml');
        await config.update('telemetry.enabled', 'enabled', vscode.ConfigurationTarget.Global);

        const service = new TelemetryService();
        service.setTestMode(false);
        service.setStudyPseudo('   ');
        assert.strictEqual(identifiedCalls.length, 0);

        await config.update('telemetry.enabled', 'disabled', vscode.ConfigurationTarget.Global);
        service.setStudyPseudo('P02');
        assert.strictEqual(identifiedCalls.length, 0);
    });

    test('initialize does not call posthog.init when telemetry is disabled', async () => {
        const config = vscode.workspace.getConfiguration('rml');
        await config.update('telemetry.enabled', 'disabled', vscode.ConfigurationTarget.Global);

        const service = new TelemetryService();
        const mockContext = createMockContext('0.0.4');
        service.initialize(mockContext);

        assert.strictEqual(initCalls.length, 0);
        assert.strictEqual(optOutCalls, 0);
        assert.strictEqual(optInCalls, 0);

        service.capture('extension_activated');
        assert.strictEqual(initCalls.length, 0);
        assert.strictEqual(captureCalls.length, 0);
    });

    test('initialize calls posthog.init when enabled and lazily initializes when enabled later before capture or setStudyPseudo', async () => {
        const config = vscode.workspace.getConfiguration('rml');
        await config.update('telemetry.enabled', 'enabled', vscode.ConfigurationTarget.Global);

        const enabledService = new TelemetryService();
        enabledService.initialize(createMockContext('0.0.4'));
        assert.strictEqual(initCalls.length, 1);
        assert.strictEqual(optInCalls, 1);

        // Runtime opt-out and re-opt-in via configuration change
        await config.update('telemetry.enabled', 'disabled', vscode.ConfigurationTarget.Global);
        assert.strictEqual(optOutCalls, 1);
        assert.strictEqual(initCalls.length, 1);

        await config.update('telemetry.enabled', 'enabled', vscode.ConfigurationTarget.Global);
        assert.strictEqual(optInCalls, 2);
        assert.strictEqual(initCalls.length, 1);

        // Lazy init on capture() when telemetry was disabled/test-gated at initialize()
        initCalls = [];
        captureCalls = [];
        const lazyCaptureService = new TelemetryService();
        lazyCaptureService.initialize(createMockContext('1.2.3', vscode.ExtensionMode.Test));
        assert.strictEqual(initCalls.length, 0);

        lazyCaptureService.setTestMode(false);
        lazyCaptureService.capture('extension_activated');
        assert.strictEqual(initCalls.length, 1);
        assert.strictEqual(captureCalls.length, 1);

        // Lazy init on setStudyPseudo() when telemetry was disabled/test-gated at initialize()
        initCalls = [];
        identifiedCalls = [];
        const lazyPseudoService = new TelemetryService();
        lazyPseudoService.initialize(createMockContext('1.2.3', vscode.ExtensionMode.Test));
        assert.strictEqual(initCalls.length, 0);

        lazyPseudoService.setTestMode(false);
        lazyPseudoService.setStudyPseudo('P42');
        assert.strictEqual(initCalls.length, 1);
        assert.strictEqual(identifiedCalls.length, 1);
        assert.deepStrictEqual(identifiedCalls[0].properties, {study_pseudo: 'P42'});
    });

    test('capture sends $app_version from context.extension.packageJSON.version', async () => {
        const config = vscode.workspace.getConfiguration('rml');
        await config.update('telemetry.enabled', 'enabled', vscode.ConfigurationTarget.Global);

        const service = new TelemetryService();
        service.initialize(createMockContext('2.5.9'));
        service.capture('extension_activated');

        assert.strictEqual(captureCalls.length, 1);
        assert.strictEqual(captureCalls[0].properties?.$app_version, '2.5.9');
        assert.notStrictEqual(captureCalls[0].properties?.$app_version, '0.0.1');

        // Fallback when packageJSON is absent
        captureCalls = [];
        const unversionedService = new TelemetryService();
        unversionedService.initialize(createMockContext(null));
        unversionedService.capture('extension_activated');

        assert.strictEqual(captureCalls.length, 1);
        assert.strictEqual(captureCalls[0].properties?.$app_version, 'unknown');
    });

    test('RmlEvalInlayHintsProvider.resolveInlayHint captures inline_evaluate_hover with hint_kind and without hint_label', async () => {
        const config = vscode.workspace.getConfiguration('rml');
        await config.update('telemetry.enabled', 'enabled', vscode.ConfigurationTarget.Global);

        const provider = new RmlEvalInlayHintsProvider({} as RmlDevClient);
        const tokenSource = new vscode.CancellationTokenSource();
        const hint = new vscode.InlayHint(
            new vscode.Position(0, 0),
            '"sensitive user value"',
            vscode.InlayHintKind.Type
        );

        try {
            telemetry.setTestMode(false);
            captureCalls = [];
            await provider.resolveInlayHint(hint, tokenSource.token);
        } finally {
            telemetry.setTestMode(true);
            tokenSource.dispose();
        }

        assert.strictEqual(captureCalls.length, 1);
        assert.strictEqual(captureCalls[0].event, 'inline_evaluate_hover');
        const props = captureCalls[0].properties!;
        assert.strictEqual(props.hint_kind, 'type');
        assert.strictEqual('hint_label' in props, false);
        assert.ok(!JSON.stringify(props).includes('sensitive user value'));
    });
});
