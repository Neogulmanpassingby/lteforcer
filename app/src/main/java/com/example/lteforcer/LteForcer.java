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
 *
 * 전략은 두 갈래다:
 *
 *  - EARLY PATH:
 *    zygote 단계에서 ClassLoader.loadClass()를 스파이해서
 *    ConnectivityService 클래스가 로딩되는 순간을 잡고
 *    생성자(ctor)를 훅 -> ctor 끝난 뒤 mNetworkRanker를 뽑아서
 *    ranker.getBestNetwork*()를 후킹.
 *
 *    => 이게 성공하면 제일 이상적.
 *
 *  - LATE PATH:
 *    system_server("android" 프로세스) 진입 후,
 *    이미 생성돼서 동작 중인 ConnectivityService를
 *    ServiceManager 통해 Binder 인스턴스로 직접 찾아서
 *    mNetworkRanker를 뽑고 거기서 getBestNetwork*()를 후킹.
 *
 *    => EARLY PATH에서 타이밍 레이스로 못 잡았을 때 백업 플랜.
 *
 * 둘 중 하나라도 성공하면 셀룰러 네트워크를 최우선으로 강제하려고 한다.
 */
public class LteForcer implements IXposedHookZygoteInit, IXposedHookLoadPackage {

    // === ROM 특화(네 디바이스에서 dump한 결과 기반) =========================
    // ROM 빌드에서 ConnectivityService가 이렇게 보인다고 했음
    // (strings에서 "android/net/connectivity/com/android/server/ConnectivityService")
    // ※ 실제로 정확한 FQCN이 다를 수도 있으니까, EARLY PATH에서 로그를 찍어서 확인도 한다.
    private static final String CONNECTIVITY_SERVICE_CLASS =
            "android.net.connectivity.com.android.server.ConnectivityService";

    // ConnectivityService 안에 존재한다고 본 필드명
    private static final String RANKER_FIELD_NAME = "mNetworkRanker";

    // === 상태 플래그 ==========================================================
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

    // -------------------------------------------------------------------------
    // 1) initZygote()
    //    - Zygote 단계에서 한 번만 불린다.
    //    - TRANSPORT_CELLULAR 상수 미리 캐시
    //    - 전역 ClassLoader.loadClass() 스파이 설치
    // -------------------------------------------------------------------------
    @Override
    public void initZygote(StartupParam startupParam) throws Throwable {
        XposedBridge.log("[LTEFORCER] initZygote: start");

        // TRANSPORT_CELLULAR 캐싱
        try {
            Class<?> nc = Class.forName("android.net.NetworkCapabilities");
            sTransportCellular = XposedHelpers.getStaticIntField(nc, "TRANSPORT_CELLULAR");
        } catch (Throwable t) {
            sTransportCellular = 0; // 보통 0이 맞긴 한데, 실패 시 안전하게 0으로 둔다.
        }
        XposedBridge.log("[LTEFORCER] initZygote: TRANSPORT_CELLULAR=" + sTransportCellular);

        installGlobalLoadClassSpy();
    }

    /**
     * EARLY PATH (전역 스파이):
     *
     *  - 모든 ClassLoader.loadClass(String ...) 호출을 감시
     *  - ConnectivityService 같은 이름이 로딩될 때 로그 남김
     *  - 정확히 우리가 기대하는 FQCN(CONNECTIVITY_SERVICE_CLASS)와 같으면
     *    그 Class<?>를 받아서 생성자(ctor) 훅을 즉시 건다.
     *
     *  - ctor 훅 안에서 mNetworkRanker를 얻고, ranker 메서드들을 후킹한다.
     */
    private void installGlobalLoadClassSpy() {
        if (sLoadClassHookInstalled) {
            XposedBridge.log("[LTEFORCER] initZygote: loadClass spy already installed, skip");
            return;
        }

        XposedBridge.log("[LTEFORCER] initZygote: installing global ClassLoader.loadClass spy");

        // ClassLoader.loadClass(String) / loadClass(String, boolean) 등 전체 메서드를 훅
        XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", new XC_MethodHook() {

            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                // 디버그 로그용 (네가 원하던 "loadClass(...)" 추적)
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
                // 이미 ctor 훅과 ranker 훅까지 설치 끝났으면 빠르게 종료
                if (sConnCtorHookInstalled && sRankerHookInstalled) {
                    return;
                }

                if (param.args == null || param.args.length == 0) return;
                Object arg0 = param.args[0];
                if (!(arg0 instanceof String)) return;
                String requestedName = (String) arg0;

                // 우리가 노리는 ConnectivityService FQCN인지 확인
                if (!CONNECTIVITY_SERVICE_CLASS.equals(requestedName)) {
                    return;
                }

                // 이 loadClass 호출 결과 = 방금 로딩된 클래스 객체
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

    // -------------------------------------------------------------------------
    // 2) handleLoadPackage()
    //
    //    - 프로세스별로 호출됨.
    //    - "android" 패키지는 system_server 프로세스.
    //    - 여기서 late hook 타이머(백업 플랜)를 세팅한다.
    // -------------------------------------------------------------------------
    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!"android".equals(lpparam.packageName)) {
            return; // system_server 외에는 관심 없음
        }

        XposedBridge.log("[LTEFORCER] handleLoadPackage(android): cl="
                + lpparam.classLoader
                + " sConnCtorHookInstalled=" + sConnCtorHookInstalled
                + " sRankerHookInstalled=" + sRankerHookInstalled
                + " sLateHookDone=" + sLateHookDone);

        XposedBridge.log("[LTEFORCER] handleLoadPackage: TRANSPORT_CELLULAR now=" + sTransportCellular);

        // 백업 플랜: 부팅 직후 이미 ConnectivityService가 다 올라간 상태일 수도 있으니
        // 메인 루퍼에서 약간 지연 후 ServiceManager를 통해 직접 후킹 시도
        scheduleLateHook(lpparam.classLoader);
    }

    /**
     * LATE PATH 스케줄:
     * system_server 메인 스레드에서 몇 초 뒤에 ConnectivityService를 ServiceManager에서 꺼내서 후킹 시도.
     */
    private void scheduleLateHook(final ClassLoader cl) {
        if (sLateHookDone) return;
        sLateHookDone = true; // 중복 실행 막기

        try {
            Handler h = new Handler(Looper.getMainLooper());
            h.postDelayed(new Runnable() {
                @Override
                public void run() {
                    tryLateHookConnectivityService(cl);
                }
            }, 5000); // 5초 후. (필요하면 더 줄여도 됨)
            XposedBridge.log("[LTEFORCER] scheduleLateHook: scheduled");
        } catch (Throwable t) {
            XposedBridge.log("[LTEFORCER] scheduleLateHook FAIL: " + t);
        }
    }

    /**
     * LATE PATH 본체:
     *  - ServiceManager.getService("connectivity")로 현재 살아있는 서비스 객체를 얻는다.
     *  - 그 안/옆에서 mNetworkRanker를 반사(reflection)로 뽑는다.
     *  - ranker 클래스에 getBestNetwork* 훅 설치.
     */
    private void tryLateHookConnectivityService(ClassLoader cl) {
        if (sRankerHookInstalled) {
            XposedBridge.log("[LTEFORCER] lateHook: ranker already hooked, skip");
            return;
        }

        try {
            // android.os.ServiceManager.getService("connectivity") 호출
            Class<?> smClz = Class.forName("android.os.ServiceManager", false, cl);
            Object binderObj = XposedHelpers.callStaticMethod(smClz, "getService", "connectivity");
            if (binderObj == null) {
                XposedBridge.log("[LTEFORCER] lateHook: connectivity binder null");
                return;
            }

            XposedBridge.log("[LTEFORCER] lateHook: binder=" + binderObj.getClass().getName());

            // 이 binderObj가 바로 ConnectivityService Stub일 수도 있고
            // Stub 안에 실제 서비스 구현 인스턴스가 들어있을 수도 있다.
            Object serviceLike = binderObj;
            Object ranker = tryGetFieldRecursive(serviceLike, RANKER_FIELD_NAME);

            if (ranker == null) {
                // 못 뽑았으면 한번 더 시도해본다:
                // 흔히 Stub.this$0, mService 같은 필드로 진짜 서비스 본체를 들고 있을 수 있음.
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

    // 편의 함수: 주어진 객체에서 해당 필드명을 리플렉션으로 안전하게 뽑기
    private Object tryGetFieldRecursive(Object obj, String fieldName) {
        if (obj == null) return null;
        try {
            return XposedHelpers.getObjectField(obj, fieldName);
        } catch (Throwable t) {
            // 실패하면 null
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // ConnectivityService 생성자 훅 (EARLY PATH)
    //
    //  - ConnectivityService 가 "이제 막 로드된 직후"에 ctor를 후킹해둔다.
    //  - ctor 실행이 끝난 뒤(this == ConnectivityService 인스턴스)
    //    mNetworkRanker를 꺼내서 rankerHooks 설치.
    // -------------------------------------------------------------------------
    private void hookConnectivityServiceConstructors(final Class<?> connClass) {
        try {
            XposedBridge.log("[LTEFORCER] hookConnectivityServiceConstructors(" + connClass.getName() + ")");

            XposedBridge.hookAllConstructors(connClass, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (sRankerHookInstalled) return; // 이미 했으면 패스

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

    // -------------------------------------------------------------------------
    // Ranker 훅 설치
    //
    //  - ranker.getBestNetworkByPolicy(...)
    //  - ranker.getBestNetwork(...)
    //
    // 각 메서드 진입 전에 후보 리스트를 보고 LTE(셀룰러) 가진 놈을 골라서
    // param.setResult(그 놈) 으로 강제 리턴한다.
    // -------------------------------------------------------------------------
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

    // -------------------------------------------------------------------------
    // 셀룰러(LTE) 네트워크 강제 선택 로직
    // -------------------------------------------------------------------------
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

    /**
     * 후보(보통 NetworkAgentInfo나 비슷한 객체 리스트)에서
     * NetworkCapabilities.hasTransport(TRANSPORT_CELLULAR) == true 인 애를 고른다.
     */
    private Object pickCellularCandidate(List<Object> candidates) {
        for (Object nai : candidates) {
            if (nai == null) continue;

            try {
                Object caps = null;

                // 1순위: nai.getCapsNoCopy()
                try {
                    caps = XposedHelpers.callMethod(nai, "getCapsNoCopy");
                } catch (Throwable t1) {
                    // 2순위: nai.getNetworkCapabilities()
                    try {
                        caps = XposedHelpers.callMethod(nai, "getNetworkCapabilities");
                    } catch (Throwable t2) {
                        // 3순위: 필드 직접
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
                    // LTE / CELLULAR 찾았다
                    return nai;
                }
            } catch (Throwable e) {
                XposedBridge.log("[LTEFORCER] candidate inspect fail: " + e);
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // 안전한 toString() (네트워크 객체 toString()이 가끔 크래시내는 경우 있음)
    // -------------------------------------------------------------------------
    private String safeToString(Object o) {
        try {
            return String.valueOf(o);
        } catch (Throwable t) {
            return "[toString() failed: " + t + "]";
        }
    }
}
