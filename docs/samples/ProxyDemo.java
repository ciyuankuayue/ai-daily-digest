import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * JDK 动态代理最小可运行示例（不依赖 Spring，javac 编译或直接 java 运行即可）。
 *
 * 运行：
 *   java ProxyDemo.java          （JDK 11+ 支持单文件源码直接运行）
 * 或：
 *   javac ProxyDemo.java && java ProxyDemo
 *
 * 这个例子要回答一个问题：**Spring 造出来的那个"代理对象"到底是什么东西？**
 * 看输出里三行关键：
 *   真实对象类名: RssFetcher            ← 你自己写的类
 *   代理对象类名: jdk.proxy1.$Proxy0    ← JDK 在运行时凭空生成的类，源码里根本不存在
 *   是同一个对象吗: false               ← 代理是"另一个对象"，只是碰巧实现了同一个接口
 */
public class ProxyDemo {

    /** 接口：代理的"通行证"。JDK 动态代理只能代理接口。 */
    interface Fetcher {
        String fetch(String url);
    }

    /** 真实实现类（你写的业务类）。 */
    static class RssFetcher implements Fetcher {
        @Override
        public String fetch(String url) {
            return "抓取结果：" + url;
        }
    }

    public static void main(String[] args) {
        Fetcher real = new RssFetcher();

        // 这一行就是 Spring 干的事：凭空造一个类，实现 Fetcher 接口
        Fetcher proxy = (Fetcher) Proxy.newProxyInstance(
                Fetcher.class.getClassLoader(),          // 用哪个类加载器
                new Class<?>[]{Fetcher.class},           // 要实现哪些接口（JDK 代理只能填接口）
                new InvocationHandler() {                // 每次调代理的方法，都会先走到这里
                    @Override
                    public Object invoke(Object p, Method method, Object[] methodArgs) throws Throwable {
                        long start = System.currentTimeMillis();
                        System.out.println("[切面] 准备执行 " + method.getName() + "()");
                        Object result = method.invoke(real, methodArgs);  // ← 这一步才真正调用真身
                        System.out.println("[切面] 执行完毕，耗时 " + (System.currentTimeMillis() - start) + "ms");
                        return result;
                    }
                });

        System.out.println("真实对象类名: " + real.getClass().getName());
        System.out.println("代理对象类名: " + proxy.getClass().getName());
        System.out.println("代理实现的接口: " + proxy.getClass().getInterfaces()[0].getName());
        System.out.println("是同一个对象吗: " + (real == proxy));
        System.out.println("---- 开始调用代理 ----");
        System.out.println("调用结果: " + proxy.fetch("https://www.ruanyifeng.com/blog/atom.xml"));
    }
}
