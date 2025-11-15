package com.example.lteforcer;

import android.os.Handler;
import android.os.Looper;

import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LTE 강제 우선 선택 모듈
 *  - EARLY PATH:
 *    zygote 단계에서 ClassLoader.loadClass()를 스파이해서
 *    ConnectivityService 클래스가 로딩되는 순간을 잡고
 *    생성자(ctor)를 훅 -> ctor 끝난 뒤 mNetworkRanker를 뽑아서
 *    ranker.getBestNetwork*()를 후킹.
 *  - LATE PATH:
 *    system_server("android" 프로세스) 진입 후,
 *    이미 생성돼서 동작 중인 ConnectivityService를
 *    ServiceManager 통해 Binder 인스턴스로 직접 찾아서
 *    mNetworkRanker를 뽑고 거기서 getBestNetwork*()를 후킹.
 */
public class LteForcer implements IXposedHookZygoteInit, IXposedHookLoadPackage {
    private static final String CONNECTIVITY_SERVICE_CLASS =
            "android.net.connectivity.com.android.server.ConnectivityService";

    private static final String RANKER_FIELD_NAME = "mNetworkRanker";
    // ConnectivityService 생성자 훅(ctor hook)을 설치했는지
    private static volatile boolean sConnCtorHookInstalled = false;
    // ranker 쪽(getBestNetwork* 훅)이 이미 설치됐는지
    private static volatile boolean sRankerHookInstalled = false;
    // 전역 ClassLoader.loadClass 스파이 훅 설치 여부
    private static volatile boolean sLoadClassHookInstalled = false;
    // 늦게(ServiceManager 경유) 후킹 시도했는지
    private static volatile boolean sLateHookDone = false;
    // NETWORK_CAPABILITIES 상수 캐시: NetworkCapabilities.TRANSPORT_CELLULAR
    private static volatile int sTransportCellular = 0;

    @Override
    public void initZygote(StartupParam startupParam) throws Throwable {
        XposedBridge.log("[LTEFORCER] initZygote: start");

        // TRANSPORT_CELLULAR 캐싱
        try {
            Class<?> nc = Class.forName("android.net.NetworkCapabilities");
            sTransportCellular = XposedHelpers.getStaticIntField(nc, "TRANSPORT_CELLULAR");
        } catch (Throwable t) {
            sTransportCellular = 0; 
        }
        XposedBridge.log("[LTEFORCER] initZygote: TRANSPORT_CELLULAR=" + sTransportCellular);

        installGlobalLoadClassSpy();
    }

    private void installGlobalLoadClassSpy() {
        if (sLoadClassHookInstalled) {
            XposedBridge.log("[LTEFORCER] initZygote: loadClass spy already installed, skip");
            return;
        }

        XposedBridge.log("[LTEFORCER] initZygote: installing global ClassLoader.loadClass spy");

        XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", new XC_MethodHook() {

            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args == null || param.args.length == 0) return;
                Object arg0 = param.args[0];
                if (!(arg0 instanceof String)) return;

                String name = (String) arg0;
                if (name.contains("ConnectivityService") || name.contains("NetworkRanker")) {
                    XposedBridge.log("[LTEFORCER] loadClass(" + name + ")");
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                if (sConnCtorHookInstalled && sRankerHookInstalled) {
                    return;
                }

                if (param.args == null || param.args.length == 0) return;
                Object arg0 = param.args[0];
                if (!(arg0 instanceof String)) return;
                String requestedName = (String) arg0;

                if (!CONNECTIVITY_SERVICE_CLASS.equals(requestedName)) {
                    return;
                }

                Class<?> cls = (Class<?>) param.getResult();
                if (cls == null) return;

                XposedBridge.log("[LTEFORCER] loadClass spy MATCH: "
                        + cls.getName()
                        + " cl=" + cls.getClassLoader()
                        + " sConnCtorHookInstalled=" + sConnCtorHookInstalled
                        + " sRankerHookInstalled=" + sRankerHookInstalled);

                if (!sConnCtorHookInstalled) {
                    hookConnectivityServiceConstructors(cls);
                    sConnCtorHookInstalled = true;
                }
            }
        });

        sLoadClassHookInstalled = true;
        XposedBridge.log("[LTEFORCER] initZygote: global loadClass spy OK");
    }

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!"android".equals(lpparam.packageName)) {
            return; 
        }

        XposedBridge.log("[LTEFORCER] handleLoadPackage(android): cl="
                + lpparam.classLoader
                + " sConnCtorHookInstalled=" + sConnCtorHookInstalled
                + " sRankerHookInstalled=" + sRankerHookInstalled
                + " sLateHookDone=" + sLateHookDone);

        XposedBridge.log("[LTEFORCER] handleLoadPackage: TRANSPORT_CELLULAR now=" + sTransportCellular);

        scheduleLateHook(lpparam.classLoader);
    }

    private void scheduleLateHook(final ClassLoader cl) {
        if (sLateHookDone) return;
        sLateHookDone = true; 

        try {
            Handler h = new Handler(Looper.getMainLooper());
            h.postDelayed(new Runnable() {
                @Override
                public void run() {
                    tryLateHookConnectivityService(cl);
                }
            }, 5000); 
            XposedBridge.log("[LTEFORCER] scheduleLateHook: scheduled");
        } catch (Throwable t) {
            XposedBridge.log("[LTEFORCER] scheduleLateHook FAIL: " + t);
        }
    }

    private void tryLateHookConnectivityService(ClassLoader cl) {
        if (sRankerHookInstalled) {
            XposedBridge.log("[LTEFORCER] lateHook: ranker already hooked, skip");
            return;
        }

        try {
            Class<?> smClz = Class.forName("android.os.ServiceManager", false, cl);
            Object binderObj = XposedHelpers.callStaticMethod(smClz, "getService", "connectivity");
            if (binderObj == null) {
                XposedBridge.log("[LTEFORCER] lateHook: connectivity binder null");
                return;
            }

            XposedBridge.log("[LTEFORCER] lateHook: binder=" + binderObj.getClass().getName());

            Object serviceLike = binderObj;
            Object ranker = tryGetFieldRecursive(serviceLike, RANKER_FIELD_NAME);

            if (ranker == null) {
              
                Object innerSvc = tryGetFieldRecursive(serviceLike, "this$0");
                if (innerSvc == null) {
                    innerSvc = tryGetFieldRecursive(serviceLike, "mService");
                }
                if (innerSvc != null) {
                    XposedBridge.log("[LTEFORCER] lateHook: found innerSvc=" + innerSvc.getClass().getName());
                    ranker = tryGetFieldRecursive(innerSvc, RANKER_FIELD_NAME);
                    serviceLike = innerSvc;
                }
            }

            if (ranker == null) {
                XposedBridge.log("[LTEFORCER] lateHook: FAILED. mNetworkRanker not found");
                return;
            }

            final Class<?> rankerCls = ranker.getClass();
            XposedBridge.log("[LTEFORCER] lateHook: SUCCESS. rankerCls="
                    + rankerCls.getName()
                    + " svcLike=" + serviceLike.getClass().getName()
                    + " obj=" + safeToString(ranker));

            installRankerHooks(rankerCls);
            sRankerHookInstalled = true;

        } catch (Throwable e) {
            XposedBridge.log("[LTEFORCER] lateHook: exception " + e);
        }
    }

    private Object tryGetFieldRecursive(Object obj, String fieldName) {
        if (obj == null) return null;
        try {
            return XposedHelpers.getObjectField(obj, fieldName);
        } catch (Throwable t) {
       
            return null;
        }
    }

    private void hookConnectivityServiceConstructors(final Class<?> connClass) {
        try {
            XposedBridge.log("[LTEFORCER] hookConnectivityServiceConstructors(" + connClass.getName() + ")");

            XposedBridge.hookAllConstructors(connClass, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (sRankerHookInstalled) return; 

                    final Object svcThis = param.thisObject;
                    if (svcThis == null) return;

                    Object ranker = null;
                    try {
                        ranker = XposedHelpers.getObjectField(svcThis, RANKER_FIELD_NAME);
                    } catch (Throwable t) {
                        XposedBridge.log("[LTEFORCER] ctorHook: cannot read field "
                                + RANKER_FIELD_NAME + ": " + t);
                    }

                    if (ranker == null) {
                        XposedBridge.log("[LTEFORCER] ctorHook: " + RANKER_FIELD_NAME + " is NULL");
                        return;
                    }

                    final Class<?> rankerCls = ranker.getClass();
                    XposedBridge.log("[LTEFORCER] ctorHook: ConnectivityService ready. rankerCls="
                            + rankerCls.getName()
                            + " obj=" + safeToString(ranker));

                    installRankerHooks(rankerCls);
                    sRankerHookInstalled = true;
                }
            });

            XposedBridge.log("[LTEFORCER] ConnectivityService ctor hook INSTALLED");

        } catch (Throwable t) {
            XposedBridge.log("[LTEFORCER] hookConnectivityServiceConstructors FAIL: " + t);
        }
    }
    private void installRankerHooks(Class<?> rankerCls) {
        try {
            XposedBridge.log("[LTEFORCER] installRankerHooks on " + rankerCls.getName());

            // getBestNetworkByPolicy(...)
            XposedBridge.hookAllMethods(rankerCls, "getBestNetworkByPolicy", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    forceCellularIfPossible(param);
                }
            });

            // getBestNetwork(...)
            XposedBridge.hookAllMethods(rankerCls, "getBestNetwork", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    forceCellularIfPossible(param);
                }
            });

            XposedBridge.log("[LTEFORCER] Ranker hooks INSTALLED on " + rankerCls.getName());

        } catch (Throwable t) {
            XposedBridge.log("[LTEFORCER] installRankerHooks FAIL: " + t);
        }
    }

    @SuppressWarnings("unchecked")
    private void forceCellularIfPossible(XC_MethodHook.MethodHookParam param) {
        if (param.args == null || param.args.length == 0) return;

        Object firstArg = param.args[0];
        if (!(firstArg instanceof List<?>)) return;

        List<Object> candidates = (List<Object>) firstArg;
        if (candidates.isEmpty()) {
            XposedBridge.log("[LTEFORCER] candidates empty -> skip");
            return;
        }

        Object lteChoice = pickCellularCandidate(candidates);
        if (lteChoice != null) {
            XposedBridge.log("[LTEFORCER] FORCING LTE default network: "
                    + safeToString(lteChoice));
            param.setResult(lteChoice); // 원래 로직 패스하고 즉시 리턴
        } else {
            XposedBridge.log("[LTEFORCER] no CELLULAR candidate. fallback to stock logic.");
        }
    }

    private Object pickCellularCandidate(List<Object> candidates) {
        for (Object nai : candidates) {
            if (nai == null) continue;

            try {
                Object caps = null;

                try {
                    caps = XposedHelpers.callMethod(nai, "getCapsNoCopy");
                } catch (Throwable t1) {
                    try {
                        caps = XposedHelpers.callMethod(nai, "getNetworkCapabilities");
                    } catch (Throwable t2) {
                        try {
                            caps = XposedHelpers.getObjectField(nai, "networkCapabilities");
                        } catch (Throwable t3) {
                            XposedBridge.log("[LTEFORCER] can't read caps: " + t3);
                        }
                    }
                }

                if (caps == null) continue;

                boolean hasCell = false;
                try {
                    hasCell = (boolean) XposedHelpers.callMethod(
                            caps,
                            "hasTransport",
                            sTransportCellular
                    );
                } catch (Throwable ht) {
                    XposedBridge.log("[LTEFORCER] hasTransport() fail: " + ht);
                }

                if (hasCell) {
                    return nai;
                }
            } catch (Throwable e) {
                XposedBridge.log("[LTEFORCER] candidate inspect fail: " + e);
            }
        }
        return null;
    }

    private String safeToString(Object o) {
        try {
            return String.valueOf(o);
        } catch (Throwable t) {
            return "[toString() failed: " + t + "]";
        }
    }
}
