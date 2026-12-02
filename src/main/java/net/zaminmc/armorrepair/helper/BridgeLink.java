package net.zaminmc.armorrepair.helper;

/**
 * The production {@link HelperLink}: a thin adapter onto the helper process
 * owned by {@link HelperBridge}. Transport failures surface as
 * {@link HelperLink.Failure} so the pure flow engine never depends on the
 * bridge's own exception type (and the headless test can stub the link).
 */
public final class BridgeLink implements HelperLink {

    /** Singleton - the link is stateless. */
    public static final BridgeLink INSTANCE = new BridgeLink();

    private BridgeLink() {
    }

    @Override
    public String ensureAlive() {
        return HelperBridge.ensureAlive();
    }

    @Override
    public boolean isAlive() {
        return HelperBridge.isAlive();
    }

    @Override
    public void key(int vk) throws Failure {
        try {
            HelperBridge.key(vk);
        } catch (HelperBridge.HelperException e) {
            throw new Failure(e.getMessage(), e);
        }
    }

    @Override
    public void hover(int screenX, int screenY) throws Failure {
        try {
            HelperBridge.hover(screenX, screenY);
        } catch (HelperBridge.HelperException e) {
            throw new Failure(e.getMessage(), e);
        }
    }

    @Override
    public void type(String text) throws Failure {
        try {
            HelperBridge.type(text);
        } catch (HelperBridge.HelperException e) {
            throw new Failure(e.getMessage(), e);
        }
    }

    @Override
    public void pressEnter() throws Failure {
        try {
            HelperBridge.pressEnter();
        } catch (HelperBridge.HelperException e) {
            throw new Failure(e.getMessage(), e);
        }
    }

    @Override
    public int[] winRect() throws Failure {
        try {
            return HelperBridge.winRect();
        } catch (HelperBridge.HelperException e) {
            throw new Failure(e.getMessage(), e);
        }
    }

    @Override
    public void saveCursor() throws Failure {
        try {
            HelperBridge.saveCursor();
        } catch (HelperBridge.HelperException e) {
            throw new Failure(e.getMessage(), e);
        }
    }

    @Override
    public void restoreCursor() throws Failure {
        try {
            HelperBridge.restoreCursor();
        } catch (HelperBridge.HelperException e) {
            throw new Failure(e.getMessage(), e);
        }
    }
}
