package com.github.linuxchina.dotenvx

import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.io.FileUtil
import com.intellij.psi.PsiManager
import com.intellij.testFramework.UsefulTestCase
import com.intellij.testFramework.builders.EmptyModuleFixtureBuilder
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class EnvPrivateKeyLookupTest : UsefulTestCase() {
    private lateinit var fixture: CodeInsightTestFixture

    override fun setUp() {
        super.setUp()
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val builder = factory.createFixtureBuilder(javaClass.simpleName)
        fixture = factory.createCodeInsightFixture(builder.fixture)
        for (root in listOf("first", "second")) {
            val directory = Files.createDirectories(Path.of(fixture.tempDirPath, root))
            builder.addModule(EmptyModuleFixtureBuilder::class.java)
                .addContentRoot(FileUtil.toSystemIndependentName(directory.toString()))
        }
        fixture.setUp()
    }

    override fun tearDown() {
        try {
            fixture.tearDown()
        } finally {
            super.tearDown()
        }
    }

    fun testLooksBesideEnvFileWhenGuessedProjectDirectoryDiffers() {
        val project = fixture.project
        val guessedDirectory = checkNotNull(project.guessProjectDir())
        val fileIndex = ProjectFileIndex.getInstance(project)
        val firstRoot = fixture.tempDirFixture.findOrCreateDir("first")
        val secondRoot = fixture.tempDirFixture.findOrCreateDir("second")
        val firstModule = checkNotNull(fileIndex.getModuleForFile(firstRoot))
        val secondModule = checkNotNull(fileIndex.getModuleForFile(secondRoot))
        assertNotSame(firstModule, secondModule)

        val root = if (guessedDirectory == firstRoot) secondRoot else firstRoot
        val id = UUID.randomUUID().toString().replace("-", "")
        val profile = "production_$id"
        val suffix = profile.uppercase()
        val publicKey = id.repeat(2)
        val privateKey = "1".repeat(64)
        fixture.tempDirFixture.createFile("${root.name}/.env.keys", "DOTENV_PRIVATE_KEY_$suffix=$privateKey\n")
        val envFile = fixture.tempDirFixture.createFile(
            "${root.name}/.env.$profile",
            "DOTENV_PUBLIC_KEY_$suffix=$publicKey\n"
        )
        val file = checkNotNull(PsiManager.getInstance(project).findFile(envFile))

        assertNull(DotenvxEncryptor.getDotenvxPrivateKey(guessedDirectory.path, profile, publicKey))
        assertEquals(privateKey, DotenvxEncryptor.getDotenvxPrivateKey(file, publicKey))
    }
}
