package medichine.mediacationalert.mytherapy.companion;

import org.json.JSONObject;

import medichine.mediacationalert.mytherapy.utils.PhoneCompanionData;

public class PhoneCompanionService extends CompanionService {
    @Override
    protected void onPayload(String type, JSONObject payload) throws Exception {
        switch (type) {
            case "pull":
                PhoneCompanionData.publishForPull(this, deliveryId());
                return;
            case "action":
                PhoneCompanionData.apply(this, payload);
                return;
            default:
                throw new IllegalArgumentException("Unsupported watch request");
        }
    }

    @Override
    protected void onLinkReady() {
        PhoneCompanionData.publish(this);
    }

    @Override
    protected void onUnbound() {
        // Medication plans and intake history belong to the phone account.
    }
}
