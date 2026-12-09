
import { useState } from 'react';
import Navigation from './components/Navigation';
import Home from './pages/Home';
import Workspace from './pages/Workspace';
import RequirementConfirmation from './pages/RequirementConfirmation';
import StoryCreation from './pages/StoryCreation';
import AssetExtraction from './pages/AssetExtraction';
import Storyboard from './pages/Storyboard';
import Canvas from './pages/Canvas';
import Replicate from './pages/Replicate';
import VideoGeneration from './pages/VideoGeneration';
import AssetLibrary from './pages/AssetLibrary';
import TemplateMarket from './pages/TemplateMarket';

function App() {
  const [currentPage, setCurrentPage] = useState(
    () => (typeof window !== 'undefined' && window.location.hash.slice(1).split('/')[0]) || 'home'
  );
  const [currentProject, setCurrentProject] = useState(null);

  const handleNavigate = (page) => {
    setCurrentPage(page);
    // 同步 hash（只保留页名，去掉详情段），支持深链/刷新保持当前页
    if (typeof window !== 'undefined') window.location.hash = page;
    window.scrollTo({ top: 0, behavior: 'smooth' });
  };

  const handleSelectProject = (project) => {
    setCurrentProject(project);
  };

  const handleSaveProject = (updatedProject) => {
    setCurrentProject(updatedProject);
  };

  const renderPage = () => {
    switch (currentPage) {
      case 'home':
        return <Home onNavigate={handleNavigate} />;
      case 'workspace':
        return (
          <Workspace
            onNavigate={handleNavigate}
            onSelectProject={handleSelectProject}
          />
        );
      case 'requirement':
        return (
          <RequirementConfirmation
            onNavigate={handleNavigate}
            onSelectProject={handleSelectProject}
          />
        );
      case 'story':
        return (
          <StoryCreation 
            currentProject={currentProject}
            onNavigate={handleNavigate}
            onSave={handleSaveProject}
          />
        );
      case 'asset':
        return (
          <AssetExtraction 
            currentProject={currentProject}
            onNavigate={handleNavigate}
            onSave={handleSaveProject}
          />
        );
      case 'storyboard':
        return (
          <Storyboard 
            currentProject={currentProject}
            onNavigate={handleNavigate}
            onSave={handleSaveProject}
          />
        );
      case 'canvas':
        return (
          <Canvas
            currentProject={currentProject}
            onNavigate={handleNavigate}
            onSave={handleSaveProject}
          />
        );
      case 'replicate':
        return <Replicate currentProject={currentProject} onNavigate={handleNavigate} />;
      case 'video':
        return (
          <VideoGeneration
            currentProject={currentProject}
            onNavigate={handleNavigate}
          />
        );
      case 'asset-library':
        return (
          <AssetLibrary
            currentProject={currentProject}
            onNavigate={handleNavigate}
            onSave={handleSaveProject}
          />
        );
      case 'template-market':
        return <TemplateMarket onNavigate={handleNavigate} />;
      default:
        return <Home onNavigate={handleNavigate} />;
    }
  };

  return (
    <div className="min-h-screen bg-bg-page">
      <Navigation currentPage={currentPage} onNavigate={handleNavigate} />
      <main className="min-h-screen">
        {renderPage()}
      </main>
    </div>
  );
}

export default App;
