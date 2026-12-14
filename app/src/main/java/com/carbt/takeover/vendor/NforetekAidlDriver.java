package com.carbt.takeover.vendor;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Parcel;

import com.carbt.takeover.profile.VehicleProfile;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * nForeTek 方案（如吉利 GKUI 的 com.nforetek.bt）的私有 AIDL。
 * 不引入 AIDL 文件，直接用原始 Binder transact；组件名、令牌、事务码都来自车型配置。
 * 每次调用：bind → transact → unbind。
 */
public class NforetekAidlDriver implements VendorBtDriver {

    private final Context ctx;
    private final VehicleProfile.Driver cfg;

    // ---- 熔断：厂家服务损坏时（如缤越上 nForeTek 的 APK 缺代码、一启动就崩），每次绑定都会让它崩溃，
    // MTK 车机每次崩溃都要做一次约 25 秒的完整异常转储（AEE），连续绑定会把整机拖到卡死。
    // 连续 TRIP_AFTER 次绑定失败后，BREAK_MS 内不再绑定，直接报不可用。
    private static final int TRIP_AFTER = 3;
    private static final long BREAK_MS = 3 * 60 * 1000L;
    private static final Object LOCK = new Object();
    private static int consecutiveFails;
    private static long brokenUntil;

    /** 厂家包状态变了（如刚 pm enable）之后调用，允许重新尝试 */
    public static void resetBreaker() {
        synchronized (LOCK) { consecutiveFails = 0; brokenUntil = 0; }
    }

    private static void checkBreaker() throws DriverException {
        synchronized (LOCK) {
            long left = brokenUntil - System.currentTimeMillis();
            if (left > 0) {
                throw new DriverException("厂家服务连续绑定失败，可能已损坏，暂停调用 " + (left / 1000 + 1)
                        + " 秒（避免反复触发它崩溃）");
            }
        }
    }

    private static void recordBindFail() {
        synchronized (LOCK) {
            if (++consecutiveFails >= TRIP_AFTER) {
                brokenUntil = System.currentTimeMillis() + BREAK_MS;
                consecutiveFails = 0;
            }
        }
    }

    private static void recordBindOk() {
        synchronized (LOCK) { consecutiveFails = 0; brokenUntil = 0; }
    }

    public NforetekAidlDriver(Context ctx, VehicleProfile.Driver cfg) {
        this.ctx = ctx.getApplicationContext();
        this.cfg = cfg;
    }

    private interface Call<T> { T run(IBinder b) throws Exception; }

    @Override public String name() { return "nforetek_aidl(" + cfg.pkg + ")"; }

    @Override public boolean supported() { return true; }

    @Override
    public boolean setEnabled(final boolean on) throws DriverException {
        return call(new Call<Boolean>() {
            @Override public Boolean run(IBinder b) throws Exception {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(cfg.token);
                    data.writeInt(on ? 1 : 0);
                    b.transact(cfg.txSetEnable, data, reply, 0);
                    reply.readException();
                    return reply.readInt() != 0;
                } finally {
                    data.recycle();
                    reply.recycle();
                }
            }
        });
    }

    @Override
    public boolean isEnabled() throws DriverException {
        return readInt(cfg.txIsEnabled) != 0;
    }

    @Override
    public Integer getState() throws DriverException {
        if (cfg.txGetState < 0) return null;
        return readInt(cfg.txGetState);
    }

    private int readInt(final int code) throws DriverException {
        return call(new Call<Integer>() {
            @Override public Integer run(IBinder b) throws Exception {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(cfg.token);
                    b.transact(code, data, reply, 0);
                    reply.readException();
                    return reply.readInt();
                } finally {
                    data.recycle();
                    reply.recycle();
                }
            }
        });
    }

    private <T> T call(Call<T> call) throws DriverException {
        checkBreaker();
        final CountDownLatch latch = new CountDownLatch(1);
        final IBinder[] holder = new IBinder[1];
        ServiceConnection conn = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName n, IBinder b) {
                holder[0] = b;
                latch.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName n) {}
        };
        Intent i = new Intent();
        i.setComponent(new ComponentName(cfg.pkg, cfg.cls));
        boolean bound;
        try {
            bound = ctx.bindService(i, conn, Context.BIND_AUTO_CREATE);
        } catch (SecurityException e) {
            throw new DriverException("绑定厂家服务被拒绝：" + e.getMessage());
        }
        if (!bound) {
            safeUnbind(conn);
            recordBindFail();
            throw new DriverException("厂家服务不可用（包被禁用或服务未就绪）：" + cfg.pkg + "/" + cfg.cls);
        }
        try {
            if (!latch.await(cfg.bindTimeoutMs, TimeUnit.MILLISECONDS) || holder[0] == null) {
                recordBindFail();
                throw new DriverException("绑定厂家服务超时 " + cfg.bindTimeoutMs + "ms");
            }
            recordBindOk();
            return call.run(holder[0]);
        } catch (DriverException e) {
            throw e;
        } catch (Exception e) {
            throw new DriverException("厂家接口调用失败：" + e);
        } finally {
            safeUnbind(conn);
        }
    }

    private void safeUnbind(ServiceConnection conn) {
        try { ctx.unbindService(conn); } catch (Exception ignore) {}
    }
}
