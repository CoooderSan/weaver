package io.ecochain.weaver.mcp.controller;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.Part;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.ui.Model;
import org.springframework.ui.ModelMap;
import org.springframework.util.AntPathMatcher;
import org.springframework.validation.BindingResult;
import org.springframework.validation.Errors;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.MatrixVariable;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.SessionAttribute;
import org.springframework.web.bind.annotation.ValueConstants;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.security.Principal;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TimeZone;

/**
 * 从应用自己的请求映射里挑出白名单接口
 * <p>
 * 映射表是唯一来源：应用没有提供的接口不会被暴露，Controller 仍保留自己的路径、参数和校验。
 * 选中后仍无法按 JSON 工具建模的绑定会在扫描期失败，不会变成无 body 的成功工具
 */
public class EndpointScanner {

    private static final AntPathMatcher MATCHER = new AntPathMatcher();
    private static final Set<Class<?>> FRAMEWORK_PARAMS = Set.of(
            HttpServletRequest.class, HttpServletResponse.class, ServletRequest.class, ServletResponse.class,
            HttpSession.class, Principal.class, Locale.class, TimeZone.class, ZoneId.class,
            Model.class, ModelMap.class, RedirectAttributes.class, BindingResult.class, Errors.class,
            UriComponentsBuilder.class, HttpMethod.class, HttpHeaders.class, WebRequest.class, NativeWebRequest.class,
            OutputStream.class, Writer.class);

    private final RequestMappingHandlerMapping mappings;

    /**
     * @param mappings 主 RequestMappingHandlerMapping；不可空
     */
    public EndpointScanner(RequestMappingHandlerMapping mappings) {
        this.mappings = mappings;
    }

    /**
     * 两条映射若会得到同一个工具名，直接失败，不静默留下先扫到的那条
     *
     * @param properties 白名单配置；不可空
     * @return 最终要暴露的工具
     */
    public List<ToolSpec> scan(McpControllerProperties properties) {
        Map<String, ToolSpec> byName = new LinkedHashMap<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : mappings.getHandlerMethods().entrySet()) {
            for (String path : paths(entry.getKey())) {
                for (String httpMethod : exposedMethods(entry.getKey(), properties)) {
                    if (!selected(path, httpMethod, properties)) {
                        continue;
                    }
                    ToolSpec spec = spec(entry.getKey(), entry.getValue(), path, httpMethod, properties);
                    ToolSpec previous = byName.putIfAbsent(spec.name(), spec);
                    if (previous != null) {
                        throw new IllegalStateException("duplicate mcp tool name '" + spec.name()
                                + "' for " + previous.httpMethod() + " " + previous.path()
                                + " and " + spec.httpMethod() + " " + spec.path());
                    }
                }
            }
        }
        return List.copyOf(byName.values());
    }

    /**
     * @param info 映射信息；不可空
     * @return 路径模板；没有模板时为空
     */
    private List<String> paths(RequestMappingInfo info) {
        var patterns = info.getPatternValues();
        return patterns.isEmpty() ? List.of() : List.copyOf(patterns);
    }

    /**
     * 映射上没有写方法时，只在白名单含 GET 时按 GET 暴露
     *
     * @param info 映射信息；不可空
     * @param properties 方法白名单；不可空
     * @return 这条映射要暴露的 HTTP 方法
     */
    private static List<String> exposedMethods(RequestMappingInfo info, McpControllerProperties properties) {
        var verbs = info.getMethodsCondition().getMethods();
        List<String> allowed = properties.methods();
        if (verbs.isEmpty()) {
            return allowed.contains("GET") ? List.of("GET") : List.of();
        }
        return verbs.stream().map(RequestMethod::name).filter(allowed::contains).toList();
    }

    /**
     * include 为空则全禁；exclude 和 hidden 优先。这里只对路由模板做扫描期过滤，
     * 实际请求路径的 exclude 由 {@link ControllerHandlerGate} 在最终 handler 上再判一次
     *
     * @param path 路径模板
     * @param httpMethod 已选中的 HTTP 方法
     * @param properties 白名单配置
     * @return true 表示可以暴露
     */
    private boolean selected(String path, String httpMethod, McpControllerProperties properties) {
        if (properties.include().isEmpty()) {
            return false;
        }
        if (properties.include().stream().noneMatch(pattern -> MATCHER.match(pattern, path))) {
            return false;
        }
        if (properties.exclude().stream().anyMatch(pattern -> MATCHER.match(pattern, path))) {
            return false;
        }
        return overrideFor(path, httpMethod, properties).map(item -> !Boolean.TRUE.equals(item.hidden())).orElse(true);
    }

    /**
     * @param info 映射信息；用来核对 consumes
     * @param handler 目标方法；不可空
     * @param path 路径模板
     * @param httpMethod 这条工具对应的 HTTP 方法
     * @param properties 白名单配置
     * @return 工具规格
     */
    private ToolSpec spec(RequestMappingInfo info, HandlerMethod handler, String path, String httpMethod,
                          McpControllerProperties properties) {
        Optional<McpControllerOverride> override = overrideFor(path, httpMethod, properties);
        String defaultName = handler.getBeanType().getSimpleName().replaceFirst("Controller$", "")
                + "_" + handler.getMethod().getName();
        String name = override.map(McpControllerOverride::name)
                .filter(value -> value != null && !value.isBlank())
                .orElse(defaultName);
        String description = override.map(McpControllerOverride::description)
                .filter(value -> value != null && !value.isBlank())
                .orElseGet(() -> handler.getMethod().getName());
        return new ToolSpec(name, description, httpMethod, path,
                parameters(handler.getMethod(), override.orElse(null), info, httpMethod),
                handler.getBeanType().getName(), handler.getMethod().toGenericString());
    }

    /**
     * 覆盖按路径模板全文相等，再按 HTTP 方法相等。Ant 模式不会暗中套到另一条路由
     *
     * @param path 路径模板
     * @param httpMethod HTTP 方法
     * @param properties 白名单配置
     * @return 唯一匹配的覆盖；没有时为空
     */
    private Optional<McpControllerOverride> overrideFor(String path, String httpMethod, McpControllerProperties properties) {
        List<McpControllerOverride> matches = properties.overrides().stream()
                .filter(item -> path.equals(item.path()))
                .filter(item -> item.method() == null || item.method().isBlank()
                        || httpMethod.equalsIgnoreCase(item.method()))
                .toList();
        if (matches.size() > 1) {
            throw new IllegalStateException("multiple mcp overrides for " + httpMethod + " " + path);
        }
        return matches.stream().findFirst();
    }

    /**
     * 选中的路由必须能按工具 schema 建模。不支持的 body 或查询绑定在这里失败，而不是启动后悄悄无 body 调用
     *
     * @param method Controller 方法；不可空
     * @param override 路径覆盖；可空
     * @param info 映射信息；不可空
     * @param httpMethod 已暴露的 HTTP 方法
     * @return 路径变量、可建模查询和 JSON 请求体
     */
    private static List<ToolSpec.ToolParameter> parameters(Method method, McpControllerOverride override,
                                                           RequestMappingInfo info, String httpMethod) {
        List<ToolSpec.ToolParameter> parameters = new ArrayList<>();
        boolean sawBody = false;
        for (Parameter parameter : method.getParameters()) {
            ToolSpec.ToolParameter mapped = mapParameter(method, parameter, override, info, httpMethod);
            if (mapped == null) {
                continue;
            }
            if ("body".equals(mapped.location())) {
                if (sawBody) {
                    throw new IllegalStateException("mcp cannot expose " + method.toGenericString()
                            + ": more than one JSON request body");
                }
                sawBody = true;
            }
            parameters.add(mapped);
        }
        return List.copyOf(parameters);
    }

    /**
     * 只把路径、可建模查询和 JSON 请求体放进工具 schema。请求头由转发配置处理，不让模型填写
     *
     * @param method Controller 方法；用于失败说明
     * @param parameter 方法参数；不可空
     * @param override 路径覆盖；可空
     * @param info 映射信息；不可空
     * @param httpMethod 已暴露的 HTTP 方法
     * @return 工具参数；框架注入参数为 null
     */
    private static ToolSpec.ToolParameter mapParameter(Method method, Parameter parameter, McpControllerOverride override,
                                                       RequestMappingInfo info, String httpMethod) {
        if (parameter.getAnnotation(RequestHeader.class) != null) {
            return null;
        }
        if (parameter.getAnnotation(RequestAttribute.class) != null
                || parameter.getAnnotation(SessionAttribute.class) != null) {
            return null;
        }
        if (frameworkInjected(parameter.getType())) {
            return null;
        }
        if (unsupportedPayload(parameter)) {
            throw new IllegalStateException("mcp cannot expose " + method.toGenericString()
                    + ": unsupported request payload binding");
        }
        if (parameter.getAnnotation(MatrixVariable.class) != null
                || parameter.getAnnotation(ModelAttribute.class) != null
                || parameter.getAnnotation(CookieValue.class) != null
                || parameter.getAnnotation(RequestPart.class) != null) {
            throw new IllegalStateException("mcp cannot expose " + method.toGenericString()
                    + ": parameter binding cannot be modeled as a JSON tool argument");
        }
        RequestBody requestBody = parameter.getAnnotation(RequestBody.class);
        if (requestBody != null) {
            return jsonBodyParameter(method, parameter, override, info, httpMethod, requestBody);
        }
        RequestParam requestParam = parameter.getAnnotation(RequestParam.class);
        if (requestParam != null) {
            return queryParameter(method, parameter, override, requestParam);
        }
        PathVariable pathVariable = parameter.getAnnotation(PathVariable.class);
        if (pathVariable != null) {
            return pathParameter(method, parameter, override, pathVariable);
        }
        throw new IllegalStateException("mcp cannot expose " + method.toGenericString()
                + ": unannotated parameter cannot be modeled as a JSON tool argument");
    }

    /**
     * JSON {@code @RequestBody} 才允许暴露。multipart、原始流和其他内容类型在扫描期拒绝，避免无 body 执行
     *
     * @param method Controller 方法
     * @param parameter 方法参数
     * @param override 路径覆盖；可空
     * @param info 映射 consumes
     * @param httpMethod HTTP 方法
     * @param requestBody 注解；不可空
     * @return body 工具参数
     */
    private static ToolSpec.ToolParameter jsonBodyParameter(Method method, Parameter parameter,
                                                            McpControllerOverride override,
                                                            RequestMappingInfo info, String httpMethod,
                                                            RequestBody requestBody) {
        if (!bodyMethod(httpMethod)) {
            throw new IllegalStateException("mcp cannot expose " + method.toGenericString()
                    + ": " + httpMethod + " cannot take a JSON request body");
        }
        if (!jsonConsumes(info)) {
            throw new IllegalStateException("mcp cannot expose " + method.toGenericString()
                    + ": request body content type is not application/json");
        }
        Class<?> type = unwrapOptional(parameter.getType(), parameter.getParameterizedType());
        String jsonType = jsonBodyType(type);
        if (jsonType == null) {
            throw new IllegalStateException("mcp cannot expose " + method.toGenericString()
                    + ": @RequestBody type is not a supported JSON binding");
        }
        String name = firstNonBlank(parameter.getName(), "body");
        String description = override == null ? "" : override.parameterDescriptions().getOrDefault(name, "");
        boolean required = requestBody.required() && parameter.getType() != Optional.class;
        return new ToolSpec.ToolParameter(name, jsonType, description, required, "body", null);
    }

    /**
     * 查询标量或标量数组可以建模；Map、文件和元素类型不明的集合拒绝，避免丢条件
     *
     * @param method Controller 方法
     * @param parameter 方法参数
     * @param override 路径覆盖；可空
     * @param requestParam 注解；不可空
     * @return 查询工具参数
     */
    private static ToolSpec.ToolParameter queryParameter(Method method, Parameter parameter,
                                                         McpControllerOverride override, RequestParam requestParam) {
        String name = firstNonBlank(requestParam.name(), requestParam.value(), parameter.getName());
        Class<?> raw = unwrapOptional(parameter.getType(), parameter.getParameterizedType());
        if (Map.class.isAssignableFrom(raw)) {
            throw new IllegalStateException("mcp cannot expose " + method.toGenericString()
                    + ": @RequestParam Map cannot be modeled as named JSON arguments");
        }
        boolean required = requestParam.required() && ValueConstants.DEFAULT_NONE.equals(requestParam.defaultValue())
                && parameter.getType() != Optional.class;
        String description = override == null ? "" : override.parameterDescriptions().getOrDefault(name, "");
        Class<?> itemType = scalarItemType(method, parameter, raw);
        if (itemType != null) {
            return new ToolSpec.ToolParameter(name, "array", description, required, "query", jsonType(itemType));
        }
        if (!scalar(raw)) {
            throw new IllegalStateException("mcp cannot expose " + method.toGenericString()
                    + ": @RequestParam type cannot be modeled as a JSON tool argument");
        }
        return new ToolSpec.ToolParameter(name, jsonType(raw), description, required, "query", null);
    }

    /**
     * 路径变量只支持标量。数组无法放进单个路径段
     *
     * @param method Controller 方法
     * @param parameter 方法参数
     * @param override 路径覆盖；可空
     * @param pathVariable 注解；不可空
     * @return 路径工具参数
     */
    private static ToolSpec.ToolParameter pathParameter(Method method, Parameter parameter,
                                                        McpControllerOverride override, PathVariable pathVariable) {
        String name = firstNonBlank(pathVariable.name(), pathVariable.value(), parameter.getName());
        Class<?> raw = unwrapOptional(parameter.getType(), parameter.getParameterizedType());
        if (raw.isArray() || Collection.class.isAssignableFrom(raw) || Map.class.isAssignableFrom(raw) || !scalar(raw)) {
            throw new IllegalStateException("mcp cannot expose " + method.toGenericString()
                    + ": @PathVariable type cannot be modeled as a JSON tool argument");
        }
        String description = override == null ? "" : override.parameterDescriptions().getOrDefault(name, "");
        return new ToolSpec.ToolParameter(name, jsonType(raw), description, pathVariable.required(), "path", null);
    }

    /**
     * @param httpMethod 已暴露的 HTTP 方法
     * @return true 表示允许带 JSON 体
     */
    private static boolean bodyMethod(String httpMethod) {
        return "POST".equals(httpMethod) || "PUT".equals(httpMethod) || "PATCH".equals(httpMethod);
    }

    /**
     * 空 consumes 按 REST JSON 处理；只要能接受 application/json 就算支持。只声明 multipart 或其他类型则拒绝
     *
     * @param info 映射信息；不可空
     * @return true 表示可以按 JSON 体建模
     */
    private static boolean jsonConsumes(RequestMappingInfo info) {
        Set<MediaType> types = info.getConsumesCondition().getConsumableMediaTypes();
        if (types.isEmpty()) {
            return true;
        }
        return types.stream().anyMatch(type -> type.isCompatibleWith(MediaType.APPLICATION_JSON));
    }

    /**
     * @param type 已解开 Optional 的参数类型
     * @return JSON Schema 类型；不支持时为 null
     */
    private static String jsonBodyType(Class<?> type) {
        if (type == String.class) {
            return "string";
        }
        if (JsonNode.class.isAssignableFrom(type) || Map.class.isAssignableFrom(type)) {
            return "object";
        }
        if (type.isArray() || Collection.class.isAssignableFrom(type) || type.isPrimitive()
                || type == byte[].class || CharSequence.class.isAssignableFrom(type)) {
            return null;
        }
        if (unsupportedPayloadClass(type) || frameworkInjected(type) || type.isInterface()) {
            return null;
        }
        return "object";
    }

    /**
     * @param method Controller 方法
     * @param parameter 方法参数
     * @param raw 已解开 Optional 的类型
     * @return 数组元素类型；不是数组或集合时为 null
     */
    private static Class<?> scalarItemType(Method method, Parameter parameter, Class<?> raw) {
        if (raw.isArray()) {
            Class<?> item = raw.getComponentType();
            if (item == null || !scalar(item)) {
                throw new IllegalStateException("mcp cannot expose " + method.toGenericString()
                        + ": array query parameter is not a scalar array");
            }
            return item;
        }
        if (!Collection.class.isAssignableFrom(raw)) {
            return null;
        }
        Type generic = parameter.getParameterizedType();
        if (generic instanceof ParameterizedType parameterized) {
            Type[] arguments = parameterized.getActualTypeArguments();
            if (arguments.length == 1) {
                Class<?> item = rawClass(arguments[0]);
                if (item != null && scalar(item)) {
                    return item;
                }
            }
        }
        throw new IllegalStateException("mcp cannot expose " + method.toGenericString()
                + ": collection query parameter is not a scalar array");
    }

    /**
     * @param type 泛型实参
     * @return 擦除后的类；无法表示时为 null
     */
    private static Class<?> rawClass(Type type) {
        if (type instanceof Class<?> raw) {
            return raw;
        }
        if (type instanceof ParameterizedType parameterized && parameterized.getRawType() instanceof Class<?> raw) {
            return raw;
        }
        return null;
    }

    /**
     * @param type 方法参数声明类型
     * @param generic 泛型信息
     * @return Optional 内层类型，否则原类型
     */
    private static Class<?> unwrapOptional(Class<?> type, Type generic) {
        if (type != Optional.class) {
            return type;
        }
        if (generic instanceof ParameterizedType parameterized) {
            Class<?> inner = rawClass(parameterized.getActualTypeArguments()[0]);
            if (inner != null) {
                return inner;
            }
        }
        return Object.class;
    }

    /**
     * @param parameter 方法参数
     * @return true 表示文件、原始流等不能当 JSON 工具参数
     */
    private static boolean unsupportedPayload(Parameter parameter) {
        return unsupportedPayloadClass(unwrapOptional(parameter.getType(), parameter.getParameterizedType()));
    }

    /**
     * @param type 参数类型
     * @return true 表示不能按 JSON 建模
     */
    private static boolean unsupportedPayloadClass(Class<?> type) {
        return MultipartFile.class.isAssignableFrom(type)
                || Part.class.isAssignableFrom(type)
                || InputStream.class.isAssignableFrom(type)
                || Reader.class.isAssignableFrom(type)
                || type == byte[].class;
    }

    /**
     * @param type 参数类型
     * @return true 表示由 Servlet / Spring 注入，不进入工具 schema
     */
    private static boolean frameworkInjected(Class<?> type) {
        if (FRAMEWORK_PARAMS.contains(type)) {
            return true;
        }
        for (Class<?> allowed : FRAMEWORK_PARAMS) {
            if (allowed.isAssignableFrom(type)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @param type Java 类型
     * @return true 表示可写成单个 JSON 标量
     */
    private static boolean scalar(Class<?> type) {
        return type == String.class
                || type == int.class || type == Integer.class || type == long.class || type == Long.class
                || type == boolean.class || type == Boolean.class
                || type == double.class || type == Double.class || type == float.class || type == Float.class
                || type == short.class || type == Short.class
                || type == byte.class || type == Byte.class
                || type == char.class || type == Character.class;
    }

    /**
     * @param primary 优先文本
     * @param secondary 备选文本
     * @param fallback 编译参数名
     * @return 第一个非空白文本
     */
    private static String firstNonBlank(String primary, String secondary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary;
        }
        if (secondary != null && !secondary.isBlank()) {
            return secondary;
        }
        return fallback;
    }

    /**
     * @param primary 优先文本
     * @param fallback 编译参数名
     * @return 第一个非空白文本
     */
    private static String firstNonBlank(String primary, String fallback) {
        return firstNonBlank(primary, null, fallback);
    }

    /**
     * @param type Java 类型；不可空
     * @return JSON Schema 类型
     */
    private static String jsonType(Class<?> type) {
        if (type == int.class || type == Integer.class || type == long.class || type == Long.class
                || type == short.class || type == Short.class || type == byte.class || type == Byte.class) {
            return "integer";
        }
        if (type == boolean.class || type == Boolean.class) {
            return "boolean";
        }
        if (type == double.class || type == Double.class || type == float.class || type == Float.class) {
            return "number";
        }
        return "string";
    }
}
