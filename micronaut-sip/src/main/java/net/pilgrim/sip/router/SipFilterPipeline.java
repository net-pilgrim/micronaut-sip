package net.pilgrim.sip.router;

import io.micronaut.context.BeanContext;
import io.micronaut.core.annotation.AnnotationValue;
import io.micronaut.inject.BeanDefinition;
import net.pilgrim.sip.annotation.SipFilter;
import net.pilgrim.sip.filter.SipFilterChain;
import net.pilgrim.sip.filter.SipServerFilter;
import net.pilgrim.sip.model.SipMethod;
import net.pilgrim.sip.model.SipRequest;
import net.pilgrim.sip.model.SipResponse;
import org.reactivestreams.Publisher;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Manages ordered {@link SipServerFilter} beans and constructs the reactive
 * {@link SipFilterChain} for each incoming SIP request using Micronaut compile-time
 * {@link BeanDefinition} annotation metadata whenever available.
 */
final class SipFilterPipeline {

    private final BeanContext beanContext;
    private final List<SipServerFilter> filters = new CopyOnWriteArrayList<>();

    SipFilterPipeline(BeanContext beanContext, List<SipServerFilter> initialFilters) {
        this.beanContext = beanContext;
        if (initialFilters != null) {
            filters.addAll(initialFilters);
            sortFilters();
        }
    }

    void addFilter(SipServerFilter filter) {
        if (filter != null) {
            filters.add(filter);
            sortFilters();
        }
    }

    void removeFilter(SipServerFilter filter) {
        if (filter != null) {
            filters.remove(filter);
        }
    }

    List<SipServerFilter> getFilters() {
        return Collections.unmodifiableList(filters);
    }

    Publisher<SipResponse> execute(SipRequest request, SipFilterChain terminal) {
        List<SipServerFilter> activeFilters = new ArrayList<>();
        for (SipServerFilter filter : filters) {
            if (matchesFilter(filter, request)) {
                activeFilters.add(filter);
            }
        }
        return buildChain(activeFilters, 0, terminal).proceed(request);
    }

    private void sortFilters() {
        filters.sort(Comparator.comparingInt(SipServerFilter::getOrder));
    }

    private boolean matchesFilter(SipServerFilter filter, SipRequest request) {
        if (!filter.matches(request)) {
            return false;
        }
        // Prefer compile-time Micronaut BeanDefinition annotation metadata (zero reflection)
        if (beanContext != null) {
            Optional<? extends BeanDefinition<?>> defOpt = beanContext.findBeanDefinition(filter.getClass());
            if (defOpt.isPresent()) {
                Optional<AnnotationValue<SipFilter>> annOpt =
                        defOpt.get().getAnnotationMetadata().findAnnotation(SipFilter.class);
                if (annOpt.isEmpty()) {
                    return true;
                }
                AnnotationValue<SipFilter> annVal = annOpt.get();
                SipMethod[] methods = annVal.enumValues("methods", SipMethod.class);
                String[] customMethods = annVal.stringValues("customMethods");
                String[] patterns = annVal.stringValues("patterns");
                return matchesAnnotationRules(methods, customMethods, patterns, request);
            }
        }
        SipFilter ann = filter.getClass().getAnnotation(SipFilter.class);
        if (ann != null) {
            return matchesAnnotationRules(ann.methods(), ann.customMethods(), ann.patterns(), request);
        }
        return true;
    }

    private static boolean matchesAnnotationRules(SipMethod[] methods,
                                                  String[] customMethods,
                                                  String[] patterns,
                                                  SipRequest request) {
        if (methods.length > 0 && !matchesMethod(methods, request.getMethod())) {
            return false;
        }
        if (customMethods.length > 0 && !matchesCustomMethod(customMethods, request.getMethodName())) {
            return false;
        }
        if (patterns.length > 0) {
            String uriStr = request.getUri() != null ? request.getUri().toString() : "";
            if (!matchesAnyPattern(patterns, uriStr)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesMethod(SipMethod[] allowed, SipMethod actual) {
        for (SipMethod m : allowed) {
            if (m == actual) return true;
        }
        return false;
    }

    private static boolean matchesCustomMethod(String[] allowed, String actual) {
        for (String cm : allowed) {
            if (cm.equalsIgnoreCase(actual)) return true;
        }
        return false;
    }

    private static boolean matchesAnyPattern(String[] patterns, String uri) {
        for (String p : patterns) {
            if (patternMatches(p, uri)) return true;
        }
        return false;
    }

    private static boolean patternMatches(String pattern, String uri) {
        if (pattern == null || pattern.isEmpty() || "/**".equals(pattern) || "*".equals(pattern)) {
            return true;
        }
        if (pattern.endsWith("/**")) {
            String prefix = pattern.substring(0, pattern.length() - 3);
            return uri.startsWith(prefix) || uri.contains(prefix);
        }
        if (pattern.endsWith("/*")) {
            String prefix = pattern.substring(0, pattern.length() - 2);
            return uri.startsWith(prefix) || uri.contains(prefix);
        }
        return uri.equals(pattern) || uri.contains(pattern);
    }

    private static SipFilterChain buildChain(List<SipServerFilter> filterList, int index, SipFilterChain terminal) {
        if (index >= filterList.size()) {
            return terminal;
        }
        SipServerFilter filter = filterList.get(index);
        return req -> filter.doFilter(req, buildChain(filterList, index + 1, terminal));
    }
}
