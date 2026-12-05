package com.xianyusmart.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xianyusmart.entity.SysLoginToken;
import com.xianyusmart.entity.SysUser;
import com.xianyusmart.mapper.SysLoginTokenMapper;
import com.xianyusmart.mapper.SysUserMapper;
import com.xianyusmart.service.bo.LoginReqBO;
import com.xianyusmart.service.bo.LoginRespBO;
import com.xianyusmart.util.JwtUtil;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuthServiceImplTest {

    @Test
    void loginAcceptsExistingBcryptHashAfterUpgrade() {
        SysUserMapper userMapper = mock(SysUserMapper.class);
        SysLoginTokenMapper tokenMapper = mock(SysLoginTokenMapper.class);
        JwtUtil jwtUtil = mock(JwtUtil.class);

        SysUser admin = new SysUser();
        admin.setId(1L);
        admin.setUsername("admin");
        String existingHash = new BCryptPasswordEncoder().encode("upgrade-password");
        admin.setPassword(existingHash);
        admin.setStatus(1);
        when(userMapper.selectOne(any())).thenReturn(admin);
        when(jwtUtil.generateToken(1L, "admin")).thenReturn("signed-token");
        when(jwtUtil.getExpiration()).thenReturn(28_800_000L);

        AuthServiceImpl service = new AuthServiceImpl();
        ReflectionTestUtils.setField(service, "sysUserMapper", userMapper);
        ReflectionTestUtils.setField(service, "sysLoginTokenMapper", tokenMapper);
        ReflectionTestUtils.setField(service, "jwtUtil", jwtUtil);

        LoginReqBO request = new LoginReqBO();
        request.setUsername("admin");
        request.setPassword("upgrade-password");
        request.setIp("127.0.0.1");
        request.setDeviceId("test");

        LoginRespBO response = service.login(request);

        assertEquals("admin", response.getUsername());
        assertEquals("signed-token", response.getToken());
        verify(tokenMapper).insert(any(SysLoginToken.class));
        verify(userMapper).updateById(admin);
    }

    @Test
    void repeatLoginsKeepActiveSessionsAndIssueDistinctTokens() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                SysLoginToken.class);
        SysUserMapper userMapper = mock(SysUserMapper.class);
        SysLoginTokenMapper tokenMapper = mock(SysLoginTokenMapper.class);
        JwtUtil jwtUtil = new JwtUtil();
        ReflectionTestUtils.setField(jwtUtil, "secret", "a-test-signing-secret-with-at-least-32-bytes");
        ReflectionTestUtils.setField(jwtUtil, "expiration", 28_800_000L);
        SysUser user = new SysUser();
        user.setId(1L);
        user.setUsername("admin");
        user.setPassword(new BCryptPasswordEncoder().encode("test-password"));
        user.setStatus(1);
        when(userMapper.selectOne(any())).thenReturn(user);

        AuthServiceImpl service = new AuthServiceImpl();
        ReflectionTestUtils.setField(service, "sysUserMapper", userMapper);
        ReflectionTestUtils.setField(service, "sysLoginTokenMapper", tokenMapper);
        ReflectionTestUtils.setField(service, "jwtUtil", jwtUtil);
        LoginReqBO request = new LoginReqBO();
        request.setUsername("admin");
        request.setPassword("test-password");
        request.setDeviceId("same-user-agent");

        String firstToken = service.login(request).getToken();
        String secondToken = service.login(request).getToken();

        String firstId = jwtUtil.parseToken(firstToken).getId();
        String secondId = jwtUtil.parseToken(secondToken).getId();
        assertNotNull(firstId);
        assertNotNull(secondId);
        assertNotEquals(firstId, secondId);
        ArgumentCaptor<SysLoginToken> sessions = ArgumentCaptor.forClass(SysLoginToken.class);
        verify(tokenMapper, times(2)).insert(sessions.capture());
        assertNotEquals(sessions.getAllValues().getFirst().getToken(), sessions.getValue().getToken());

        ArgumentCaptor<LambdaQueryWrapper<SysLoginToken>> cleanupQueries = ArgumentCaptor.captor();
        verify(tokenMapper, times(2)).delete(cleanupQueries.capture());
        for (LambdaQueryWrapper<SysLoginToken> query : cleanupQueries.getAllValues()) {
            String sql = query.getSqlSegment();
            assertTrue(sql.contains("user_id ="));
            assertTrue(sql.contains("AND expire_time <="));
        }
    }
}
