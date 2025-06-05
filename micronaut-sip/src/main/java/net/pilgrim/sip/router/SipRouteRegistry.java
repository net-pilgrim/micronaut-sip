package net.pilgrim.sip.router;

import io.micronaut.context.BeanContext;
import io.micronaut.core.annotation.AnnotationValue;
import io.micronaut.inject.BeanDefinition;
import io.micronaut.inject.ExecutableMethod;
import net.pilgrim.sip.annotation.*;
import net.pilgrim.sip.model.SipMethod;
import net.pilgrim.sip.model.SipRequest;
import net.pilgrim.sip.session.SipSession;
import net.pilgrim.sip.session.SipSessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * Registry responsible for discovering, deduplicating, and matching {@link SipRoute}
 * and {@link SipErrorRoute} handlers registered via Micronaut AOT {@link ExecutableMethod}
 * or standalone reflection fallback.
 */
final class SipRouteRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(SipRouteRegistry.class);

    private record MethodMapping<A extends Annotation>(
            Class<A> annotationClass,
            SipMethod method,
            Function<A, String> pathExtractor
    ) {}

    private static final List<MethodMapping<?>> METHOD_MAPPINGS = List.of(
            new MethodMapping<>(OnInvite.class, SipMethod.INVITE, OnInvite::value),
            new MethodMapping<>(OnAck.class, SipMethod.ACK, OnAck::value),
            new MethodMapping<>(OnBye.class, SipMethod.BYE, OnBye::value),
            new MethodMapping<>(OnCancel.class, SipMethod.CANCEL, OnCancel::value),
            new MethodMapping<>(OnOptions.class, SipMethod.OPTIONS, OnOptions::value),
            new MethodMapping<>(OnRegister.class, SipMethod.REGISTER, OnRegister::value),
            new MethodMapping<>(OnMessage.class, SipMethod.MESSAGE, OnMessage::value),
            new MethodMapping<>(OnInfo.class, SipMethod.INFO, OnInfo::value),
            new MethodMapping<>(OnPrack.class, SipMethod.PRACK, OnPrack::value),
            new MethodMapping<>(OnSubscribe.class, SipMethod.SUBSCRIBE, OnSubscribe::value),
            new MethodMapping<>(OnNotify.class, SipMethod.NOTIFY, OnNotify::value),
            new MethodMapping<>(OnRefer.class, SipMethod.REFER, OnRefer::value),
            new MethodMapping<>(OnUpdate.class, SipMethod.UPDATE, OnUpdate::value),
            new MethodMapping<>(OnPublish.class, SipMethod.PUBLISH, OnPublish::value)
    );

    private final BeanContext beanContext;
    private final List<SipRoute> routes = new CopyOnWriteArrayList<>();
    private final List<SipErrorRoute> errorRoutes = new CopyOnWriteArrayList<>();

    SipRouteRegistry(BeanContext beanContext) {
        this.beanContext = beanContext;
    }

    @SuppressWarnings("unchecked")
    <B> void process(BeanDefinition<B> beanDefinition, ExecutableMethod<B, ?> method) {
        if (method.hasAnnotation(SipError.class)) {
            AnnotationValue<SipError> errorAnn = method.getAnnotation(SipError.class);
            Class<? extends Throwable> exType = errorAnn != null
                    ? (Class<? extends Throwable>) errorAnn.classValue().orElse(Throwable.class)
                    : Throwable.class;
            int status = errorAnn != null ? errorAnn.intValue("status").orElse(-1) : -1;
            B controllerInstance = beanContext.getBean(beanDefinition);
            SipErrorRoute errorRoute = new SipErrorRoute(exType, status, controllerInstance, (ExecutableMethod<Object, ?>) method);
            errorRoutes.add(errorRoute);
            LOG.info("Registered SIP error handler for {}: {}.{}()", exType.getSimpleName(),
                    beanDefinition.getBeanType().getSimpleName(), method.getMethodName());
            return;
        }

        String prefix = beanDefinition.stringValue(SipController.class).orElse("");
        SipMethod sipMethod = null;
        String customMethod = null;
        String path = "";

        AnnotationValue<OnSipMethod> ann = method.findAnnotation(OnSipMethod.class).orElse(null);
        if (ann != null) {
            sipMethod = ann.enumValue(SipMethod.class).orElse(SipMethod.INVITE);
            customMethod = ann.stringValue("custom").filter(s -> !s.isEmpty()).orElse(null);
            path = ann.stringValue("path").orElse("");
        }

        if (path.isEmpty()) {
            for (MethodMapping<?> mapping : METHOD_MAPPINGS) {
                if (method.hasAnnotation(mapping.annotationClass())) {
                    sipMethod = mapping.method();
                    path = method.stringValue(mapping.annotationClass()).orElse("");
                    break;
                }
            }
        }

        if (sipMethod == null && customMethod == null) {
            return;
        }

        String combinedPattern = combinePattern(prefix, path);
        B controllerInstance = beanContext.getBean(beanDefinition);
        addRoute(new SipRoute(sipMethod, customMethod, combinedPattern, controllerInstance, (ExecutableMethod<Object, ?>) method));
        LOG.info("Registered SIP route: {} '{}' -> {}.{}()",
                customMethod != null ? customMethod : sipMethod,
                combinedPattern,
                beanDefinition.getBeanType().getSimpleName(),
                method.getMethodName());
    }

    @SuppressWarnings("unchecked")
    void registerController(Object controller) {
        Class<?> clazz = controller.getClass();
        if (beanContext != null) {
            try {
                BeanDefinition<?> beanDef = beanContext.getBeanDefinition(clazz);
                for (ExecutableMethod<?, ?> method : beanDef.getExecutableMethods()) {
                    process((BeanDefinition<Object>) beanDef, (ExecutableMethod<Object, ?>) method);
                }
                return;
            } catch (Exception e) {
                LOG.debug("Could not resolve BeanDefinition for {}, falling back to reflection: {}", clazz.getName(), e.getMessage());
            }
        }

        SipController controllerAnn = clazz.getAnnotation(SipController.class);
        String prefix = controllerAnn != null ? controllerAnn.value() : "";

        for (Method method : clazz.getMethods()) {
            if (method.isAnnotationPresent(SipError.class)) {
                SipError errorAnn = method.getAnnotation(SipError.class);
                SipErrorRoute errorRoute = new SipErrorRoute(errorAnn.value(), errorAnn.status(), controller, method);
                errorRoutes.add(errorRoute);
                LOG.info("Registered fallback SIP error handler for {}: {}.{}()", errorAnn.value().getSimpleName(),
                        clazz.getSimpleName(), method.getName());
                continue;
            }

            if (method.isAnnotationPresent(OnSipMethod.class)) {
                OnSipMethod ann = method.getAnnotation(OnSipMethod.class);
                String pattern = combinePattern(prefix, ann.path());
                addRoute(new SipRoute(ann.value(), ann.custom(), pattern, controller, method));
                continue;
            }

            for (MethodMapping<?> mapping : METHOD_MAPPINGS) {
                if (registerRouteIfPresent(method, mapping, controller, prefix)) {
                    break;
                }
            }
        }
    }

    private <A extends Annotation> boolean registerRouteIfPresent(
            Method method, MethodMapping<A> mapping, Object controller, String prefix) {
        A ann = method.getAnnotation(mapping.annotationClass());
        if (ann == null) {
            return false;
        }
        String pattern = combinePattern(prefix, mapping.pathExtractor().apply(ann));
        addRoute(new SipRoute(mapping.method(), null, pattern, controller, method));
        return true;
    }

    private synchronized void addRoute(SipRoute newRoute) {
        for (SipRoute existing : routes) {
            if (existing.getMethod() == newRoute.getMethod()
                    && Objects.equals(existing.getCustomMethod(), newRoute.getCustomMethod())
                    && Objects.equals(existing.getUriPattern(), newRoute.getUriPattern())) {
                String desc = (newRoute.getCustomMethod() != null ? newRoute.getCustomMethod() : newRoute.getMethod())
                        + " '" + newRoute.getUriPattern() + "'";
                throw new IllegalStateException("Duplicate SIP route detected for " + desc + ": already handled by "
                        + existing.getControllerInstance().getClass().getName());
            }
        }
        routes.add(newRoute);
        routes.sort(null);
    }

    private static String combinePattern(String prefix, String value) {
        if (prefix == null || prefix.isEmpty()) return value != null ? value : "";
        if (value == null || value.isEmpty()) return prefix;
        return prefix + "/" + value;
    }

    SipRoute matchRoute(SipRequest request, SipSessionManager sessionManager) {
        SipRoute matchedRoute = null;
        for (SipRoute route : routes) {
            if (route.matches(request)) {
                matchedRoute = route;
                break;
            }
        }

        // Prefer dialog-specific route over catch-all for in-dialog requests
        if ((matchedRoute == null || matchedRoute.getUriPattern().isEmpty())
                && request.getMethod() != SipMethod.INVITE
                && sessionManager != null) {
            SipSession session = sessionManager.getSession(request.getCallId());
            if (session != null && session.getAttribute("originalInvite") instanceof SipRequest origInvite) {
                for (SipRoute route : routes) {
                    if (route.getMethod() == request.getMethod()
                            && !route.getUriPattern().isEmpty()
                            && route.matchesUri(origInvite)) {
                        return route;
                    }
                }
            }
        }
        return matchedRoute;
    }

    SipRoute findMatchingRoute(SipRequest request) {
        for (SipRoute route : routes) {
            if (route.matches(request)) {
                return route;
            }
        }
        return null;
    }

    boolean hasUriMatch(SipRequest request) {
        for (SipRoute route : routes) {
            if (route.matchesUri(request)) {
                return true;
            }
        }
        return false;
    }

    SipErrorRoute findBestErrorRoute(Throwable cause) {
        SipErrorRoute best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (SipErrorRoute route : errorRoutes) {
            if (route.matches(cause)) {
                int distance = getInheritanceDistance(route.getExceptionType(), cause.getClass());
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = route;
                }
            }
        }
        return best;
    }

    private static int getInheritanceDistance(Class<?> target, Class<?> actual) {
        int distance = 0;
        Class<?> current = actual;
        while (current != null && target.isAssignableFrom(current)) {
            if (current.equals(target)) {
                return distance;
            }
            distance++;
            current = current.getSuperclass();
        }
        return distance;
    }

    String getAllowedMethods() {
        Set<String> methodNames = new LinkedHashSet<>();
        methodNames.add("INVITE");
        methodNames.add("ACK");
        methodNames.add("BYE");
        methodNames.add("CANCEL");
        methodNames.add("OPTIONS");
        for (SipRoute route : routes) {
            if (route.getCustomMethod() != null && !route.getCustomMethod().isEmpty()) {
                methodNames.add(route.getCustomMethod().toUpperCase(Locale.ROOT));
            } else if (route.getMethod() != null) {
                methodNames.add(route.getMethod().name());
            }
        }
        return String.join(", ", methodNames);
    }

    List<SipRoute> getRoutes() {
        return routes;
    }

    List<SipErrorRoute> getErrorRoutes() {
        return Collections.unmodifiableList(errorRoutes);
    }
}
