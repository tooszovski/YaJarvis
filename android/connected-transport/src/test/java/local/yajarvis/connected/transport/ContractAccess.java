package local.yajarvis.connected.transport;

import java.util.Locale;
import local.yajarvis.remote.AuthScheme;
import local.yajarvis.remote.CredentialSlot;
import local.yajarvis.remote.HttpMethod;
import local.yajarvis.remote.RemoteBudget;
import local.yajarvis.remote.RemoteHost;
import local.yajarvis.remote.Revocation;
import local.yajarvis.remote.SendGate;
import local.yajarvis.remote.SendPermit;
import local.yajarvis.remote.WireRequest;
import local.yajarvis.remote.ai.AiCodecs;
import local.yajarvis.remote.ai.AiProvider;
import local.yajarvis.remote.ai.ModelProfile;
import local.yajarvis.remote.ai.ReasoningControl;

/**
 * TEST ONLY. Kotlin "internal" is public in the bytecode, and Java does not check it. This class gives the transport
 * tests the real send gate of :remote-contract, the real AI codecs and off-table requests for the route refusal tests.
 * The main sources never do this: the source policy test refuses a WireRequest constructor call there.
 */
public final class ContractAccess {
    private ContractAccess() {
    }

    /** Any request, also one that no codec builds. The WireRequest init checks still apply. */
    public static WireRequest wireRequest(RemoteHost host, HttpMethod method, String path, AuthScheme auth,
            CredentialSlot slot, long generation, byte[] body, RemoteBudget budget) {
        return new WireRequest(host, method, path, auth, slot, generation, body, budget);
    }

    /** The request of the real AI codec of [provider], with a synthetic reviewed model. */
    public static WireRequest aiRequest(AiProvider provider, String text, long generation) {
        String id = "synthetic-" + provider.name().toLowerCase(Locale.ROOT);
        ReasoningControl reasoning;
        switch (provider) {
            case OPENAI: reasoning = ReasoningControl.OPENAI_EFFORT_NONE; break;
            case GEMINI: reasoning = ReasoningControl.GEMINI_THINKING_LOW; break;
            case GROK: reasoning = ReasoningControl.NOT_SENT; break;
            default: throw new IllegalArgumentException("Unknown provider");
        }
        ModelProfile model = new ModelProfile(provider, id, "synthetic-model", "Синтетическая", reasoning);
        return AiCodecs.INSTANCE.of(provider).request(model, text, generation);
    }

    /** The real SendGate of :remote-contract, as exchange() drives it. */
    public static final class Gate {
        private final SendGate gate = new SendGate();

        public SendPermit arm() {
            return gate.arm(gate.version());
        }

        public Revocation invalidate() {
            return gate.invalidate();
        }

        /** True when the permit was consumed. Call it once, after the transport returned. */
        public boolean release(SendPermit permit) {
            return gate.release(permit);
        }
    }
}
