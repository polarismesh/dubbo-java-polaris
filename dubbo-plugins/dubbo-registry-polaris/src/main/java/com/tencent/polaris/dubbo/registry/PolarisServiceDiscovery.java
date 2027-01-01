/*
 * Tencent is pleased to support the open source community by making dubbo-polaris-java available.
 *
 * Copyright (C) 2021 Tencent. All rights reserved.
 *
 * Licensed under the BSD 3-Clause License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://opensource.org/licenses/BSD-3-Clause
 *
 * Unless required by applicable law or agreed to in writing, software distributed
 * under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR
 * CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */

package com.tencent.polaris.dubbo.registry;

import com.tencent.polaris.api.core.ConsumerAPI;
import com.tencent.polaris.api.listener.ServiceListener;
import com.tencent.polaris.api.plugin.lossless.LosslessActionProvider;
import com.tencent.polaris.api.pojo.DefaultBaseInstance;
import com.tencent.polaris.api.pojo.Instance;
import com.tencent.polaris.api.pojo.ServiceChangeEvent;
import com.tencent.polaris.api.pojo.ServiceInfo;
import com.tencent.polaris.api.rpc.UnWatchServiceRequest;
import com.tencent.polaris.api.rpc.WatchServiceRequest;
import com.tencent.polaris.api.utils.StringUtils;
import com.tencent.polaris.common.registry.PolarisOperator;
import com.tencent.polaris.common.registry.PolarisOperators;
import com.tencent.polaris.common.utils.Consts;
import com.tencent.polaris.plugin.lossless.common.HttpLosslessActionProvider;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.utils.CollectionUtils;
import org.apache.dubbo.common.utils.ConcurrentHashSet;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.registry.client.AbstractServiceDiscovery;
import org.apache.dubbo.registry.client.DefaultServiceInstance;
import org.apache.dubbo.registry.client.ServiceInstance;
import org.apache.dubbo.registry.client.event.ServiceInstancesChangedEvent;
import org.apache.dubbo.registry.client.event.listener.ServiceInstancesChangedListener;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ScopeModelUtil;

public class PolarisServiceDiscovery extends AbstractServiceDiscovery {

    private final PolarisOperator operator;

    private final ConsumerAPI consumerAPI;

    private final Map<String, ServiceListener> listenerMap = new ConcurrentHashMap<>();

    private final Map<String, Set<ServiceInstancesChangedListener>> serviceListeners = new ConcurrentHashMap<>();

    private final List<ServiceInstance> dubboInstances = new CopyOnWriteArrayList<>();

    public PolarisServiceDiscovery(ApplicationModel applicationModel, URL url) {
        super(applicationModel, url);
        this.operator = PolarisOperators.loadOrStoreForGovernance(url.getHost(), url.getPort(), url.getParameters());
        this.consumerAPI = operator.getConsumerAPI();
    }

    @Override
    protected void doRegister(ServiceInstance instance) throws RuntimeException {
        dubboInstances.add(instance);
        Map<String, String> metadata = new HashMap<>(instance.getMetadata());
        metadata.remove(Consts.INSTANCE_WEIGHT);
        metadata.remove(Consts.INSTANCE_VERSION);
        if (CollectionUtils.isEmptyMap(metadata)) {
            metadata = new HashMap<>();
        }
        metadata.replaceAll((s, s2) -> StringUtils.defaultString(s2));
        String version = applicationModel.getApplicationConfigManager().getApplication()
                .map(ApplicationConfig::getVersion)
                .orElse(null);
        int weight = Integer.parseInt(instance.getMetadata(Consts.INSTANCE_WEIGHT, "100"));
        if (operator.getPolarisConfig().isLosslessEnabled()) {
            doLosslessRegister(instance, metadata, version, weight);
        } else {
            operator.register(serviceName, instance.getHost(), instance.getPort(), "dubbo",
                    version, weight, metadata);
        }
    }

    private void doLosslessRegister(ServiceInstance instance, Map<String, String> metadata, String version,
            int weight) {
        DefaultBaseInstance baseInstance = new DefaultBaseInstance();
        baseInstance.setNamespace(operator.getPolarisConfig().getNamespace());
        baseInstance.setService(serviceName);
        baseInstance.setHost(instance.getHost());
        baseInstance.setPort(instance.getPort());

        Runnable registerAction = () -> operator.register(
                serviceName, instance.getHost(), instance.getPort(), "dubbo", version, weight, metadata);
        Runnable deregisterAction = () -> operator.deregister(
                serviceName, instance.getHost(), instance.getPort());
        LosslessActionProvider actionProvider = new HttpLosslessActionProvider(
                registerAction, deregisterAction, instance.getPort(), baseInstance,
                operator.getSdkContext().getExtensions());
        operator.getLosslessAPI().setLosslessActionProvider(baseInstance, actionProvider);
        operator.getLosslessAPI().losslessRegister(baseInstance);
    }

    @Override
    protected void doUnregister(ServiceInstance instance) {
        operator.deregister(
                serviceName,
                instance.getHost(),
                instance.getPort()
        );
    }

    @Override
    protected void doDestroy() throws Exception {
        for (ServiceInstance instance : dubboInstances) {
            doUnregister(instance);
        }
        operator.destroy();
    }

    @Override
    public Set<String> getServices() {
        return operator.getServices().stream().map(ServiceInfo::getService).collect(Collectors.toSet());
    }

    @Override
    public List<ServiceInstance> getInstances(String serviceName) throws NullPointerException {
        Instance[] instances = operator.getAvailableInstances(serviceName, true);
        if (Objects.isNull(instances) || instances.length == 0) {
            return Collections.emptyList();
        }
        List<ServiceInstance> ret = new ArrayList<>(instances.length);
        for (Instance instance : instances) {
            DefaultServiceInstance serviceInstance =
                    new DefaultServiceInstance(
                            instance.getService(),
                            instance.getHost(), instance.getPort(),
                            ScopeModelUtil.getApplicationModel(registryURL.getScopeModel()));
            serviceInstance.setMetadata(instance.getMetadata());
            serviceInstance.setEnabled(!instance.isIsolated());
            serviceInstance.setHealthy(instance.isHealthy());
            ret.add(serviceInstance);
        }
        return ret;
    }

    @Override
    public void addServiceInstancesChangedListener(ServiceInstancesChangedListener
            listener) throws NullPointerException, IllegalArgumentException {
        if (!instanceListeners.add(listener)) {
            return;
        }
        //TODO 日志
        Set<String> services = listener.getServiceNames();
        for (String service : services) {
            serviceListeners.computeIfAbsent(service, name -> new ConcurrentHashSet<>());
            serviceListeners.get(service).add(listener);

            // 按照一个 service 一个 ServiceListener 的纬度
            listenerMap.computeIfAbsent(service, s -> {
                ServiceListener serviceListener = new InnerServiceListener(service);
                WatchServiceRequest request = new WatchServiceRequest();
                request.setNamespace(operator.getPolarisConfig().getNamespace());
                request.setService(service);
                request.setListeners(Collections.singletonList(serviceListener));
                consumerAPI.watchService(request);
                return serviceListener;
            });

        }
    }

    @Override
    public void removeServiceInstancesChangedListener(ServiceInstancesChangedListener
            listener) throws IllegalArgumentException {
        if (!instanceListeners.remove(listener)) {
            return;
        }
        //TODO 日志
        Set<String> services = listener.getServiceNames();
        for (String service : services) {
            Set<ServiceInstancesChangedListener> listeners = serviceListeners.get(service);
            listeners.remove(listener);
            if (CollectionUtils.isEmpty(listeners)) {
                serviceListeners.remove(service);

                ServiceListener serviceListener = listenerMap.remove(service);
                if (Objects.nonNull(serviceListener)) {
                    UnWatchServiceRequest request = UnWatchServiceRequest.UnWatchServiceRequestBuilder
                            .anUnWatchServiceRequest()
                            .namespace(operator.getPolarisConfig().getNamespace())
                            .service(service)
                            .listeners(Collections.singletonList(serviceListener))
                            .build();
                    consumerAPI.unWatchService(request);
                }
            }
        }
    }

    private class InnerServiceListener implements ServiceListener {

        private final String service;

        private InnerServiceListener(String service) {
            this.service = service;
        }

        @Override
        public void onEvent(ServiceChangeEvent event) {
            String serviceName = event.getServiceKey().getService();
            // 注意，这里不能走 Event 里面的服务数据列表，必须要走 ConsumerAPI 重新走正常的 Router 能力过滤掉隔离、权重为0的实例
            Instance[] instances = operator.getAvailableInstances(serviceName, true);
            if (Objects.isNull(instances) || instances.length == 0) {
                return;
            }
            List<ServiceInstance> serviceInstances = new ArrayList<>(instances.length);
            for (Instance instance : instances) {
                DefaultServiceInstance serviceInstance =
                        new DefaultServiceInstance(
                                instance.getService(),
                                instance.getHost(), instance.getPort(),
                                ScopeModelUtil.getApplicationModel(registryURL.getScopeModel()));
                serviceInstance.setMetadata(instance.getMetadata());
                serviceInstance.setEnabled(!instance.isIsolated());
                serviceInstance.setHealthy(instance.isHealthy());
                serviceInstances.add(serviceInstance);
            }

            Set<ServiceInstancesChangedListener> listeners = serviceListeners.getOrDefault(service,
                    Collections.emptySet());

            ServiceInstancesChangedEvent changedEvent = new ServiceInstancesChangedEvent(serviceName, serviceInstances);
            listeners.forEach(listener -> listener.onEvent(changedEvent));
        }
    }
}
