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
            throw new DriverException("厂家服务不可用（包被禁用或服务未就绪）：" + cfg.pkg + "/" + cfg.cls);
        }
        try {
            if (!latch.await(cfg.bindTimeoutMs, TimeUnit.MILLISECONDS) || holder[0] == null) {
                throw new DriverException("绑定厂家服务超时 " + cfg.bindTimeoutMs + "ms");
            }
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
